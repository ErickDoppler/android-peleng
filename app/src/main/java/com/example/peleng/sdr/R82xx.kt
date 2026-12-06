/*
 * Rafael Micro R820T / R820T2 / R828D tuner.
 *
 * A Kotlin port of tuner_r82xx.c from librtlsdr (osmocom rtl-sdr), which is
 * itself derived from the Linux kernel r820t driver by Mauro Carvalho Chehab
 * and Steve Markgraf. GPL-2.0-or-later.
 *
 * Only what a direction finder needs is ported: init, tune, manual gain and
 * IF bandwidth. No analog TV, no DVB-T2/ISDB-T tables.
 */
package com.example.peleng.sdr

import java.io.IOException

internal class R82xx(
    private val usb: RtlUsb,
    private val i2c: Int,
    private val chip828d: Boolean,
    private val blogV4: Boolean,
    var xtal: Int,
) {
    companion object {
        const val IF_FREQ = 3_570_000
        private const val REG0 = 5
        private const val NUM = 30
        private const val VER_NUM = 49

        private val INIT = intArrayOf(
            0x83, 0x32, 0x75, 0xc0, 0x40, 0xd6, 0x6c, 0xf5, 0x63, 0x75, 0x68, 0x6c,
            0x83, 0x80, 0x00, 0x0f, 0x00, 0xc0, 0x30, 0x48, 0xcc, 0x60, 0x00, 0x54,
            0xae, 0x4a, 0xc0, 0x00, 0x00, 0x00,
        )

        // freq MHz, open_d, rf_mux_ploy, tf_c, xtal_cap20p, xtal_cap10p, xtal_cap0p
        private val RANGES = arrayOf(
            intArrayOf(0, 0x08, 0x02, 0xdf, 0x02, 0x01, 0x00),
            intArrayOf(50, 0x08, 0x02, 0xbe, 0x02, 0x01, 0x00),
            intArrayOf(55, 0x08, 0x02, 0x8b, 0x02, 0x01, 0x00),
            intArrayOf(60, 0x08, 0x02, 0x7b, 0x02, 0x01, 0x00),
            intArrayOf(65, 0x08, 0x02, 0x69, 0x02, 0x01, 0x00),
            intArrayOf(70, 0x08, 0x02, 0x58, 0x02, 0x01, 0x00),
            intArrayOf(75, 0x00, 0x02, 0x44, 0x02, 0x01, 0x00),
            intArrayOf(80, 0x00, 0x02, 0x44, 0x02, 0x01, 0x00),
            intArrayOf(90, 0x00, 0x02, 0x34, 0x01, 0x01, 0x00),
            intArrayOf(100, 0x00, 0x02, 0x34, 0x01, 0x01, 0x00),
            intArrayOf(110, 0x00, 0x02, 0x24, 0x01, 0x01, 0x00),
            intArrayOf(120, 0x00, 0x02, 0x24, 0x01, 0x01, 0x00),
            intArrayOf(140, 0x00, 0x02, 0x14, 0x01, 0x01, 0x00),
            intArrayOf(180, 0x00, 0x02, 0x13, 0x00, 0x00, 0x00),
            intArrayOf(220, 0x00, 0x02, 0x13, 0x00, 0x00, 0x00),
            intArrayOf(250, 0x00, 0x02, 0x11, 0x00, 0x00, 0x00),
            intArrayOf(280, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00),
            intArrayOf(310, 0x00, 0x41, 0x00, 0x00, 0x00, 0x00),
            intArrayOf(450, 0x00, 0x41, 0x00, 0x00, 0x00, 0x00),
            intArrayOf(588, 0x00, 0x40, 0x00, 0x00, 0x00, 0x00),
            intArrayOf(650, 0x00, 0x40, 0x00, 0x00, 0x00, 0x00),
        )

        private val LNA_STEPS = intArrayOf(0, 9, 13, 40, 38, 13, 31, 22, 26, 31, 26, 14, 19, 5, 35, 13)
        private val MIXER_STEPS = intArrayOf(0, 5, 10, 10, 19, 9, 10, 25, 17, 10, 8, 16, 13, 6, 3, -8)
        private val LPF_BW = intArrayOf(1700000, 1600000, 1550000, 1450000, 1200000, 900000, 700000, 550000, 450000, 350000)
        private const val HP_BW1 = 350000
        private const val HP_BW2 = 380000

        /** Tenths of a dB, as the original reports them. */
        val GAINS = intArrayOf(
            0, 9, 14, 27, 37, 77, 87, 125, 144, 157, 166, 197, 207, 229, 254, 280, 297,
            328, 338, 364, 372, 386, 402, 421, 434, 439, 445, 480, 496,
        )
    }

    private val regs = IntArray(NUM)
    private var intFreq = 0
    private var hasLock = false
    private var input = 0
    private var filCal = 0
    private var initDone = false

    // ---------------------------------------------------------------- I2C

    private fun shadowEqual(reg: Int, v: IntArray, len: Int): Boolean {
        val r = reg - REG0
        if (r < 0 || len < 0 || len > NUM - r) return false
        for (i in 0 until len) if (regs[r + i] != v[i]) return false
        return true
    }

    private fun shadowStore(reg: Int, v: IntArray, len: Int) {
        var r = reg - REG0
        var l = len
        var off = 0
        if (r < 0) {
            l += r
            off = -r
            r = 0
        }
        if (l <= 0) return
        if (l > NUM - r) l = NUM - r
        for (i in 0 until l) regs[r + i] = v[off + i]
    }

    private fun write(reg0: Int, v: IntArray, len0: Int = v.size) {
        if (shadowEqual(reg0, v, len0)) return
        shadowStore(reg0, v, len0)
        var reg = reg0
        var len = len0
        var pos = 0
        while (len > 0) {
            val size = if (len > 7) 7 else len
            val buf = ByteArray(size + 1)
            buf[0] = reg.toByte()
            for (i in 0 until size) buf[1 + i] = v[pos + i].toByte()
            val rc = usb.i2cWrite(i2c, buf, size + 1)
            if (rc != size + 1) throw IOException("R82xx i2c write failed reg=0x%02x rc=%d".format(reg, rc))
            reg += size
            len -= size
            pos += size
        }
    }

    private fun writeReg(reg: Int, v: Int) = write(reg, intArrayOf(v), 1)

    private fun writeMask(reg: Int, v: Int, mask: Int) {
        val cur = regs[reg - REG0]
        writeReg(reg, (cur and mask.inv()) or (v and mask))
    }

    private fun bitrev(b: Int): Int {
        val lut = intArrayOf(0x0, 0x8, 0x4, 0xc, 0x2, 0xa, 0x6, 0xe, 0x1, 0x9, 0x5, 0xd, 0x3, 0xb, 0x7, 0xf)
        return (lut[b and 0xf] shl 4) or lut[(b shr 4) and 0xf]
    }

    private fun read(reg: Int, len: Int): IntArray {
        if (usb.i2cWrite(i2c, byteArrayOf(reg.toByte()), 1) != 1) throw IOException("R82xx i2c addr failed")
        val b = usb.i2cRead(i2c, len) ?: throw IOException("R82xx i2c read failed")
        return IntArray(len) { bitrev(b[it].toInt() and 0xff) }
    }

    // ------------------------------------------------------------- tuning

    private fun setMux(freqHz: Long) {
        val mhz = (freqHz / 1_000_000L).toInt()
        var i = 0
        while (i < RANGES.size - 1) {
            if (mhz < RANGES[i + 1][0]) break
            i++
        }
        val r = RANGES[i]
        writeMask(0x17, r[1], 0x08)
        writeMask(0x1a, r[2], 0xc3)
        writeReg(0x1b, r[3])
        // XTAL_HIGH_CAP_0P is what the original selects for every chip.
        writeMask(0x10, r[6], 0x0b)
        writeMask(0x08, 0x00, 0x3f)
        writeMask(0x09, 0x00, 0x3f)
    }

    private fun mask8(reg: Int, v: Int, mask: Int) = (reg and mask.inv()) or (v and mask)

    private fun setPll(freqHz: Long) {
        val freqKhz = (freqHz + 500) / 1000
        val pllRef = xtal.toLong()
        val vcoMin = 1_770_000L
        val vcoMax = vcoMin * 2
        var mixDiv = 2
        var divNum = 0

        writeMask(0x1a, 0x00, 0x0c)
        val r = IntArray(7) { regs[0x10 - REG0 + it] }
        r[0] = mask8(r[0], 0, 0x10)
        r[2] = mask8(r[2], 0x80, 0xe0)

        while (mixDiv <= 64) {
            val v = freqKhz * mixDiv
            if (v >= vcoMin && v < vcoMax) {
                var divBuf = mixDiv
                while (divBuf > 2) {
                    divBuf = divBuf shr 1
                    divNum++
                }
                break
            }
            mixDiv = mixDiv shl 1
        }

        val data = read(0x00, 5)
        val vcoPowerRef = if (chip828d) 1 else 2
        val fine = (data[4] and 0x30) shr 4
        if (fine > vcoPowerRef) divNum -= 1 else if (fine < vcoPowerRef) divNum += 1
        r[0] = mask8(r[0], divNum shl 5, 0xe0)

        val vcoFreq = freqHz * mixDiv
        val vcoDiv = (pllRef + 65536L * vcoFreq) / (2 * pllRef)
        val nint = (vcoDiv / 65536L).toInt()
        val sdm = (vcoDiv % 65536L).toInt()
        if (nint > (128 / vcoPowerRef) - 1) throw IOException("R82xx: no valid PLL values for $freqHz Hz")
        val ni = (nint - 13) / 4
        val si = nint - 4 * ni - 13
        r[4] = ni + (si shl 6)
        r[2] = mask8(r[2], if (sdm == 0) 0x08 else 0x00, 0x08)
        r[5] = sdm and 0xff
        r[6] = sdm shr 8
        write(0x10, r, 7)

        var lock = IntArray(3)
        for (i in 0 until 2) {
            lock = read(0x00, 3)
            if (lock[2] and 0x40 != 0) break
            if (i == 0) writeMask(0x12, 0x60, 0xe0) // didn't lock: more VCO current
        }
        if (lock[2] and 0x40 == 0) {
            hasLock = false
            return
        }
        hasLock = true
        writeMask(0x1a, 0x08, 0x08) // autotune 8 kHz
    }

    private fun sysfreqSel() {
        // DVB-T 8 MHz defaults, the only profile rtl-sdr ever uses.
        val mixerTop = 0x24
        val lnaTop = 0xe5
        val cpCur = 0x38
        val divBufCur = 0x30
        val lnaVthL = 0x53
        val mixerVthL = 0x75
        val lnaDischarge = 14
        val filterCur = 0x40

        writeMask(0x1d, lnaTop, 0xc7)
        writeMask(0x1c, mixerTop, 0xf8)
        writeReg(0x0d, lnaVthL)
        writeReg(0x0e, mixerVthL)
        input = 0
        writeMask(0x05, 0x00, 0x60)
        writeMask(0x06, 0x00, 0x08)
        writeMask(0x11, cpCur, 0x38)
        writeMask(0x17, divBufCur, 0x30)
        writeMask(0x0a, filterCur, 0x60)

        writeMask(0x1d, 0, 0x38)
        writeMask(0x1c, 0, 0x04)
        writeMask(0x06, 0, 0x40)
        writeMask(0x1a, 0x30, 0x30)
        writeMask(0x1d, 0x18, 0x38)
        writeMask(0x1c, mixerTop, 0x04)
        writeMask(0x1e, lnaDischarge, 0x1f)
        writeMask(0x1a, 0x20, 0x30)
    }

    private fun setTvStandard() {
        val filCalLo = 56_000_000L
        val filtGain = 0x10
        val imgR = 0x00
        val filtQ = 0x10
        val hpCor = 0x6b
        val extEnable = 0x60
        val loopThrough = 0x01
        val ltAtt = 0x00
        val fltExtWidest = 0x00
        val polyfilCur = 0x60

        for (i in 0 until NUM) regs[i] = INIT[i]
        writeMask(0x0c, 0x00, 0x0f)
        writeMask(0x13, VER_NUM, 0x3f)
        writeMask(0x1d, 0x00, 0x38)
        intFreq = 3_570_000

        for (i in 0 until 2) {
            writeMask(0x0b, hpCor, 0x60)
            writeMask(0x0f, 0x04, 0x04)
            writeMask(0x10, 0x00, 0x03)
            setPll(filCalLo)
            if (!hasLock) return
            writeMask(0x0b, 0x10, 0x10)
            writeMask(0x0b, 0x00, 0x10)
            writeMask(0x0f, 0x00, 0x04)
            val d = read(0x00, 5)
            filCal = d[4] and 0x0f
            if (filCal != 0 && filCal != 0x0f) break
        }
        if (filCal == 0x0f) filCal = 0

        writeMask(0x0a, filtQ or filCal, 0x1f)
        writeMask(0x0b, hpCor, 0xef)
        writeMask(0x07, imgR, 0x80)
        writeMask(0x06, filtGain, 0x30)
        writeMask(0x1e, extEnable, 0x60)
        writeMask(0x05, loopThrough, 0x80)
        writeMask(0x1f, ltAtt, 0x80)
        writeMask(0x0f, fltExtWidest, 0x80)
        writeMask(0x19, polyfilCur, 0x60)
    }

    fun init() {
        regs.fill(0)
        write(0x05, INIT, INIT.size)
        setTvStandard()
        sysfreqSel()
        initDone = true
    }

    fun setFreq(freq: Long) {
        val v4 = blogV4
        val upconv = if (v4 && freq < 28_800_000L) freq + 28_800_000L else freq
        val lo = upconv + intFreq
        setMux(lo)
        setPll(lo)
        if (!hasLock) return

        if (v4) {
            val openD = if (freq <= 2_200_000L || (freq in 85_000_000L..112_000_000L) ||
                (freq in 172_000_000L..242_000_000L)) 0x00 else 0x08
            writeMask(0x17, openD, 0x08)
            val band = when {
                freq <= 28_800_000L -> 1 // HF
                freq < 250_000_000L -> 2 // VHF
                else -> 3                // UHF
            }
            if (band == 1) {
                writeMask(0x1a, 0x40, 0xc3)
                writeReg(0x1b, 0x00)
            }
            if (band != input) {
                input = band
                val cable2 = if (band == 1) 0x08 else 0x00
                writeMask(0x06, cable2, 0x08)
                usb.gpioOutput(5)
                usb.gpioBit(5, cable2 == 0)
                writeMask(0x05, if (band == 2) 0x40 else 0x00, 0x40)
                writeMask(0x05, if (band == 3) 0x00 else 0x20, 0x20)
            }
        } else if (chip828d) {
            val sel = if (freq > 345_000_000L) 0x00 else 0x60
            if (sel != input) {
                input = sel
                writeMask(0x05, sel, 0x60)
            }
        }
    }

    /** Manual gain, [gainTenths] in 0.1 dB. */
    fun setGainManual(gainTenths: Int) {
        var total = 0
        var mix = 0
        var lna = 0
        writeMask(0x05, 0x10, 0x10) // LNA auto off
        writeMask(0x07, 0x00, 0x10) // mixer auto off
        read(0x00, 4)
        writeMask(0x0c, 0x08, 0x9f) // VGA fixed, 16.3 dB
        for (i in 0 until 15) {
            if (total >= gainTenths) break
            total += LNA_STEPS[++lna]
            if (total >= gainTenths) break
            total += MIXER_STEPS[++mix]
        }
        writeMask(0x05, lna, 0x0f)
        writeMask(0x07, mix, 0x0f)
    }

    /** Sets the IF filter for [bwIn] and returns the resulting IF frequency. */
    fun setBandwidth(bwIn: Int): Int {
        var bw = bwIn
        var real = 0
        val reg0a: Int
        var reg0b: Int
        if (bw > 7_000_000) {
            reg0a = 0x10; reg0b = 0x0b; intFreq = 4_570_000
        } else if (bw > 6_000_000) {
            reg0a = 0x10; reg0b = 0x2a; intFreq = 4_570_000
        } else if (bw > LPF_BW[0] + HP_BW1 + HP_BW2) {
            reg0a = 0x10; reg0b = 0x6b; intFreq = 3_570_000
        } else {
            reg0a = 0x00
            reg0b = 0x80
            intFreq = 2_300_000
            if (bw > LPF_BW[0] + HP_BW1) {
                bw -= HP_BW2
                intFreq += HP_BW2
                real += HP_BW2
            } else {
                reg0b = reg0b or 0x20
            }
            if (bw > LPF_BW[0]) {
                bw -= HP_BW1
                intFreq += HP_BW1
                real += HP_BW1
            } else {
                reg0b = reg0b or 0x40
            }
            var i = 0
            while (i < LPF_BW.size) {
                if (bw > LPF_BW[i]) break
                i++
            }
            i = (i - 1).coerceIn(0, LPF_BW.size - 1)
            reg0b = reg0b or (15 - i)
            real += LPF_BW[i]
            intFreq -= real / 2
        }
        writeMask(0x0a, reg0a, 0x10)
        writeMask(0x0b, reg0b, 0xef)
        return intFreq
    }

    fun standby() {
        if (!initDone) return
        try {
            writeReg(0x06, 0xb1); writeReg(0x05, 0xa0); writeReg(0x07, 0x3a)
            writeReg(0x08, 0x40); writeReg(0x09, 0xc0); writeReg(0x0a, 0x36)
            writeReg(0x0c, 0x35); writeReg(0x0f, 0x68); writeReg(0x11, 0x03)
            writeReg(0x17, 0xf4); writeReg(0x19, 0x0c)
        } catch (_: IOException) {
        }
    }
}
