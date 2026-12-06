/*
 * An opened RTL2832U + R820T/R828D dongle. Port of the open/tune paths of
 * librtlsdr (osmocom rtl-sdr, GPL-2.0-or-later).
 */
package com.example.peleng.sdr

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException

class RtlDevice private constructor(
    private val conn: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val ep: UsbEndpoint,
    private val usb: RtlUsb,
) {
    companion object {
        const val XTAL = 28_800_000
        private const val R820T_ADDR = 0x34
        private const val R828D_ADDR = 0x74
        private const val CHECK_REG = 0x00
        private const val CHECK_VAL = 0x69

        private val FIR = intArrayOf(
            -54, -36, -41, -40, -32, -14, 14, 53,
            101, 156, 215, 273, 327, 372, 404, 421,
        )

        private val KNOWN = setOf(
            0x0bda to 0x2832, 0x0bda to 0x2838, 0x0413 to 0x6680, 0x0413 to 0x6f0f,
            0x0458 to 0x707f, 0x0ccd to 0x00a9, 0x0ccd to 0x00b3, 0x0ccd to 0x00b4,
            0x0ccd to 0x00b5, 0x0ccd to 0x00b7, 0x0ccd to 0x00b8, 0x0ccd to 0x00b9,
            0x0ccd to 0x00c0, 0x0ccd to 0x00c6, 0x0ccd to 0x00d3, 0x0ccd to 0x00d7,
            0x0ccd to 0x00e0, 0x1554 to 0x5020, 0x15f4 to 0x0131, 0x15f4 to 0x0133,
            0x185b to 0x0620, 0x185b to 0x0650, 0x185b to 0x0680, 0x1b80 to 0xd393,
            0x1b80 to 0xd394, 0x1b80 to 0xd395, 0x1b80 to 0xd397, 0x1b80 to 0xd398,
            0x1b80 to 0xd39d, 0x1b80 to 0xd3a4, 0x1b80 to 0xd3a8, 0x1b80 to 0xd3af,
            0x1b80 to 0xd3b0, 0x1d19 to 0x1101, 0x1d19 to 0x1102, 0x1d19 to 0x1103,
            0x1d19 to 0x1104, 0x1f4d to 0xa803, 0x1f4d to 0xb803, 0x1f4d to 0xc803,
            0x1f4d to 0xd286, 0x1f4d to 0xd803,
        )

        fun isRtl(d: UsbDevice) = (d.vendorId to d.productId) in KNOWN

        fun find(m: UsbManager): List<UsbDevice> = m.deviceList.values.filter { isRtl(it) }

        fun open(m: UsbManager, dev: UsbDevice): RtlDevice {
            val conn = m.openDevice(dev) ?: throw IOException("USB open failed (permission?)")
            try {
                val iface = dev.getInterface(0)
                var ep: UsbEndpoint? = null
                for (i in 0 until iface.endpointCount) {
                    val e = iface.getEndpoint(i)
                    if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK && e.direction == UsbConstants.USB_DIR_IN) ep = e
                }
                if (ep == null) throw IOException("no bulk IN endpoint")
                if (!conn.claimInterface(iface, true)) throw IOException("cannot claim interface")
                val d = RtlDevice(conn, iface, ep, RtlUsb(conn))
                d.init(dev)
                return d
            } catch (e: Exception) {
                conn.close()
                throw if (e is IOException) e else IOException(e.message ?: e.toString())
            }
        }
    }

    var tunerName = "?"
        private set
    private lateinit var tuner: R82xx
    private var tunXtal = XTAL
    private var rate = 0
    private var freq = 0L
    private var ppm = 0

    private fun rtlXtalCorrected(): Double = XTAL * (1.0 + ppm / 1e6)

    private fun init(dev: UsbDevice) {
        usb.writeReg(BLK_USB, USB_SYSCTL, 0x09, 1)
        initBaseband()

        usb.setRepeater(true)
        val isR820 = usb.i2cReadReg(R820T_ADDR, CHECK_REG) == CHECK_VAL
        val isR828 = !isR820 && usb.i2cReadReg(R828D_ADDR, CHECK_REG) == CHECK_VAL
        if (!isR820 && !isR828) {
            usb.setRepeater(false)
            throw IOException("Unsupported tuner (only R820T/R820T2/R828D are handled)")
        }
        val manu = try { dev.manufacturerName ?: "" } catch (_: Exception) { "" }
        val prod = try { dev.productName ?: "" } catch (_: Exception) { "" }
        val blogV4 = isR828 && manu == "RTLSDRBlog" && prod.startsWith("Blog V4") && !prod.startsWith("Blog V4L")
        tunXtal = if (isR828 && !blogV4) 16_000_000 else XTAL
        tunerName = when {
            blogV4 -> "R828D (Blog V4)"
            isR828 -> "R828D"
            else -> "R820T"
        }

        usb.demodWrite(1, 0xb1, 0x1a, 1) // disable zero-IF
        usb.demodWrite(0, 0x08, 0x4d, 1) // only the in-phase ADC input
        setIfFreq(R82xx.IF_FREQ)
        usb.demodWrite(1, 0x15, 0x01, 1) // spectrum inversion

        tuner = R82xx(usb, if (isR828) R828D_ADDR else R820T_ADDR, isR828, blogV4, tunXtal)
        tuner.init()
        usb.setRepeater(false)
    }

    private fun initBaseband() {
        usb.writeReg(BLK_USB, USB_SYSCTL, 0x09, 1)
        usb.writeReg(BLK_USB, USB_EPA_MAXPKT, 0x0002, 2)
        usb.writeReg(BLK_USB, USB_EPA_CTL, 0x1002, 2)
        usb.writeReg(BLK_SYS, SYS_DEMOD_CTL_1, 0x22, 1)
        usb.writeReg(BLK_SYS, SYS_DEMOD_CTL, 0xe8, 1)
        usb.demodWrite(1, 0x01, 0x14, 1)
        usb.demodWrite(1, 0x01, 0x10, 1)
        usb.demodWrite(1, 0x15, 0x00, 1)
        usb.demodWrite(1, 0x16, 0x0000, 2)
        for (i in 0 until 6) usb.demodWrite(1, 0x16 + i, 0x00, 1)
        setFir()
        usb.demodWrite(0, 0x19, 0x05, 1)
        usb.demodWrite(1, 0x93, 0xf0, 1)
        usb.demodWrite(1, 0x94, 0x0f, 1)
        usb.demodWrite(1, 0x11, 0x00, 1)
        usb.demodWrite(1, 0x04, 0x00, 1)
        usb.demodWrite(0, 0x61, 0x60, 1)
        usb.demodWrite(0, 0x06, 0x80, 1)
        usb.demodWrite(1, 0xb1, 0x1b, 1)
        usb.demodWrite(0, 0x0d, 0x83, 1)
    }

    private fun setFir() {
        val fir = IntArray(20)
        for (i in 0 until 8) fir[i] = FIR[i] and 0xff
        var i = 0
        while (i < 8) {
            val v0 = FIR[8 + i]
            val v1 = FIR[8 + i + 1]
            fir[8 + i * 3 / 2] = (v0 shr 4) and 0xff
            fir[8 + i * 3 / 2 + 1] = ((v0 shl 4) or ((v1 shr 8) and 0x0f)) and 0xff
            fir[8 + i * 3 / 2 + 2] = v1 and 0xff
            i += 2
        }
        for (k in 0 until 20) usb.demodWrite(1, 0x1c + k, fir[k], 1)
    }

    private fun setIfFreq(f: Int) {
        val v = (-(f * 4194304.0 / rtlXtalCorrected())).toInt()
        usb.demodWrite(1, 0x19, (v shr 16) and 0x3f, 1)
        usb.demodWrite(1, 0x1a, (v shr 8) and 0xff, 1)
        usb.demodWrite(1, 0x1b, v and 0xff, 1)
    }

    private fun setSampleFreqCorrection(p: Int) {
        val offs = (p * -1 * 16777216L / 1_000_000L).toInt()
        usb.demodWrite(1, 0x3f, offs and 0xff, 1)
        usb.demodWrite(1, 0x3e, (offs shr 8) and 0x3f, 1)
    }

    /** Applies sample rate, ppm, centre frequency and a fixed manual gain. */
    fun configure(rateHz: Int, freqHz: Long, gainTenths: Int, ppmCorr: Int) {
        ppm = ppmCorr
        tuner.xtal = (tunXtal * (1.0 + ppm / 1e6)).toInt()

        if (rateHz <= 225_000 || rateHz > 3_200_000 || (rateHz in 300_001..900_000)) {
            throw IOException("sample rate $rateHz not supported by the resampler")
        }
        var ratio = ((XTAL.toDouble() * 4194304.0) / rateHz).toLong()
        ratio = ratio and 0x0ffffffcL
        val real = XTAL.toDouble() * 4194304.0 /
            (ratio or ((ratio and 0x08000000L) shl 1)).toDouble()
        rate = real.toInt()

        usb.setRepeater(true)
        val ifFreq = tuner.setBandwidth(rate)
        usb.setRepeater(false)
        setIfFreq(ifFreq)

        usb.demodWrite(1, 0x9f, ((ratio shr 16) and 0xffff).toInt(), 2)
        usb.demodWrite(1, 0xa1, (ratio and 0xffff).toInt(), 2)
        setSampleFreqCorrection(ppm)
        usb.demodWrite(1, 0x01, 0x14, 1)
        usb.demodWrite(1, 0x01, 0x10, 1)

        setCenterFreq(freqHz)
        usb.setRepeater(true)
        tuner.setGainManual(gainTenths)
        usb.setRepeater(false)
        resetBuffer()
    }

    fun setCenterFreq(f: Long) {
        usb.setRepeater(true)
        try {
            tuner.setFreq(f)
        } finally {
            usb.setRepeater(false)
        }
        freq = f
    }

    val sampleRate: Int get() = rate

    private fun resetBuffer() {
        usb.writeReg(BLK_USB, USB_EPA_CTL, 0x1002, 2)
        usb.writeReg(BLK_USB, USB_EPA_CTL, 0x0000, 2)
    }

    /** Blocking read of raw unsigned 8-bit IQ; returns bytes read or <0. */
    fun read(buf: ByteArray, len: Int): Int = conn.bulkTransfer(ep, buf, len, 1000)

    fun close() {
        try {
            usb.setRepeater(true)
            tuner.standby()
            usb.setRepeater(false)
            usb.writeReg(BLK_SYS, SYS_DEMOD_CTL, 0x20, 1)
        } catch (_: Exception) {
        }
        try { conn.releaseInterface(iface) } catch (_: Exception) {}
        conn.close()
    }
}
