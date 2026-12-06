/*
 * RTL2832U register access over the Android USB host API.
 *
 * A Kotlin port of the register protocol in librtlsdr (osmocom rtl-sdr,
 * GPL-2.0-or-later), so this file and its siblings in this package are
 * covered by the same licence.
 */
package com.example.peleng.sdr

import android.hardware.usb.UsbDeviceConnection

internal const val BLK_DEMOD = 0
internal const val BLK_USB = 1
internal const val BLK_SYS = 2
internal const val BLK_IIC = 6

internal const val USB_SYSCTL = 0x2000
internal const val USB_EPA_CTL = 0x2148
internal const val USB_EPA_MAXPKT = 0x2158
internal const val SYS_DEMOD_CTL = 0x3000
internal const val SYS_GPO = 0x3001
internal const val SYS_GPOE = 0x3003
internal const val SYS_GPD = 0x3004
internal const val SYS_DEMOD_CTL_1 = 0x300b

internal class RtlUsb(private val c: UsbDeviceConnection) {
    private companion object {
        const val CTRL_IN = 0xC0   // vendor | device-to-host
        const val CTRL_OUT = 0x40  // vendor | host-to-device
        const val TIMEOUT = 300
    }

    fun writeArray(block: Int, addr: Int, data: ByteArray, len: Int): Int =
        c.controlTransfer(CTRL_OUT, 0, addr, (block shl 8) or 0x10, data, len, TIMEOUT)

    fun readArray(block: Int, addr: Int, len: Int): ByteArray? {
        val b = ByteArray(len)
        val r = c.controlTransfer(CTRL_IN, 0, addr, block shl 8, b, len, TIMEOUT)
        return if (r < 0) null else b
    }

    fun readReg(block: Int, addr: Int, len: Int): Int {
        val d = ByteArray(2)
        c.controlTransfer(CTRL_IN, 0, addr, block shl 8, d, len, TIMEOUT)
        return ((d[1].toInt() and 0xff) shl 8) or (d[0].toInt() and 0xff)
    }

    fun writeReg(block: Int, addr: Int, v: Int, len: Int): Int {
        val d = ByteArray(2)
        d[0] = (if (len == 1) v and 0xff else (v shr 8) and 0xff).toByte()
        d[1] = (v and 0xff).toByte()
        return c.controlTransfer(CTRL_OUT, 0, addr, (block shl 8) or 0x10, d, len, TIMEOUT)
    }

    fun demodRead(page: Int, addr: Int, len: Int): Int {
        val d = ByteArray(2)
        c.controlTransfer(CTRL_IN, 0, (addr shl 8) or 0x20, page, d, len, TIMEOUT)
        return ((d[1].toInt() and 0xff) shl 8) or (d[0].toInt() and 0xff)
    }

    /** 0 on success, -1 on failure, like the original. */
    fun demodWrite(page: Int, addr: Int, v: Int, len: Int): Int {
        val d = ByteArray(2)
        d[0] = (if (len == 1) v and 0xff else (v shr 8) and 0xff).toByte()
        d[1] = (v and 0xff).toByte()
        val r = c.controlTransfer(CTRL_OUT, 0, (addr shl 8) or 0x20, 0x10 or page, d, len, TIMEOUT)
        demodRead(0x0a, 0x01, 1)
        return if (r == len) 0 else -1
    }

    fun i2cWrite(addr: Int, data: ByteArray, len: Int): Int = writeArray(BLK_IIC, addr, data, len)

    fun i2cRead(addr: Int, len: Int): ByteArray? = readArray(BLK_IIC, addr, len)

    fun i2cReadReg(addr: Int, reg: Int): Int {
        writeArray(BLK_IIC, addr, byteArrayOf(reg.toByte()), 1)
        val b = readArray(BLK_IIC, addr, 1) ?: return -1
        return b[0].toInt() and 0xff
    }

    fun setRepeater(on: Boolean) {
        demodWrite(1, 0x01, if (on) 0x18 else 0x10, 1)
    }

    fun gpioOutput(gpio: Int) {
        val g = 1 shl gpio
        var r = readReg(BLK_SYS, SYS_GPD, 1)
        writeReg(BLK_SYS, SYS_GPD, r and g.inv(), 1)
        r = readReg(BLK_SYS, SYS_GPOE, 1)
        writeReg(BLK_SYS, SYS_GPOE, r or g, 1)
    }

    fun gpioBit(gpio: Int, value: Boolean) {
        val g = 1 shl gpio
        val r = readReg(BLK_SYS, SYS_GPO, 1)
        writeReg(BLK_SYS, SYS_GPO, if (value) r or g else r and g.inv(), 1)
    }
}
