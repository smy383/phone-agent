package org.mogee.phoneagent.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher

class AdbKeyTest {
    /** 맥의 진짜 adb 키(~/.android/adbkey)로 만든 공개키가 adb 가 만든 adbkey.pub 과 똑같아야 한다 */
    @Test fun publicKeyMatchesRealAdb() {
        val home = System.getProperty("user.home")
        val priv = File(home, ".android/adbkey"); val pub = File(home, ".android/adbkey.pub")
        assumeTrue(priv.exists() && pub.exists())
        val pem = priv.readText().lines().filter { !it.startsWith("-----") }.joinToString("")
        val key = AdbKey.fromPkcs8(Base64.getDecoder().decode(pem))
        val mine = Base64.getEncoder().encodeToString(AdbKey.androidPublicKey(key.pub))
        assertEquals(pub.readText().trim().split(" ")[0], mine)
    }

    /** 서명 = PKCS#1 v1.5 (00 01 FF.. 00 + SHA1 DigestInfo + 토큰) 을 개인키로 — 손으로 만든 것과 같아야 */
    @Test fun signatureIsPkcs1Sha1OfToken() {
        val g = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val key = AdbKey.fromPkcs8(g.generateKeyPair().private.encoded)
        val token = ByteArray(20) { it.toByte() }
        val sig = key.sign(token)
        val c = Cipher.getInstance("RSA/ECB/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key.pub)
        val em = c.doFinal(sig).let { if (it.size < 256) ByteArray(256 - it.size) + it else it }
        val ps = ByteArray(256 - 3 - 35) { 0xff.toByte() }
        val want = byteArrayOf(0, 1) + ps + byteArrayOf(0) + AdbKey.SHA1_DIGEST_INFO + token
        assertArrayEquals(want, em)
    }

    @Test fun pubKeyLayout() {
        val g = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val key = AdbKey.fromPkcs8(g.generateKeyPair().private.encoded)
        val b = ByteBuffer.wrap(AdbKey.androidPublicKey(key.pub)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(524, b.capacity())
        assertEquals(64, b.int)
        val n0inv = b.int.toLong() and 0xffffffffL
        val n0 = key.pub.modulus.and(BigInteger.valueOf(0xffffffffL)).toLong()
        assertEquals(0L, (n0 * n0inv + 1) and 0xffffffffL)   // n0 * n0inv ≡ -1 (mod 2^32)
    }

    @Test fun headerChecksumAndMagic() {
        val h = ByteBuffer.wrap(AdbConnection.header(AdbConnection.CNXN, 1, 2, byteArrayOf(1, 2, (0xff).toByte()))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbConnection.CNXN, h.int); assertEquals(1, h.int); assertEquals(2, h.int)
        assertEquals(3, h.int); assertEquals(258, h.int); assertEquals(AdbConnection.CNXN.inv(), h.int)
    }
}
