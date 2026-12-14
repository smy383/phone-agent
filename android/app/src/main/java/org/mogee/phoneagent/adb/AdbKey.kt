package org.mogee.phoneagent.adb

import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/**
 * 상대 폰(adbd)에 '이 컴퓨터'로 인증할 RSA 키 — 컴퓨터의 ~/.android/adbkey 와 같은 역할.
 * 상대 폰은 처음 한 번 '이 컴퓨터의 USB 디버깅 허용'을 묻고, '항상 허용'이면 다음부터 이 키로 바로 붙는다.
 * 안드로이드 기기 표준 adb 형식만 쓴다(안드로이드 의존 없음 — 맥에서 단위 시험 가능).
 */
class AdbKey(private val priv: RSAPrivateCrtKey) {
    val pub: RSAPublicKey = KeyFactory.getInstance("RSA")
        .generatePublic(RSAPublicKeySpec(priv.modulus, priv.publicExponent)) as RSAPublicKey

    /** AUTH TOKEN(20바이트) 서명 — adb 는 토큰을 이미 SHA-1 해시된 값으로 보고 PKCS#1 v1.5 로 서명한다 */
    fun sign(token: ByteArray): ByteArray {
        val s = Signature.getInstance("NONEwithRSA")
        s.initSign(priv)
        s.update(SHA1_DIGEST_INFO)
        s.update(token)
        return s.sign()
    }

    /** AUTH RSAPUBLICKEY 내용 = base64(안드로이드 공개키 구조) + " 이름" + NUL */
    fun publicKeyPayload(name: String): ByteArray =
        (Base64.getEncoder().encodeToString(androidPublicKey(pub)) + " " + name.replace(Regex("[^\\w@.-]"), "_") + "\u0000").toByteArray()

    companion object {
        /** SHA-1 DigestInfo 머리(ASN.1) — adb 의 RSA_sign(NID_sha1) 과 같은 결과 */
        val SHA1_DIGEST_INFO = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)

        private const val WORDS = 64   // 2048비트 = 32비트 낱말 64개

        /** 앱 폴더의 키를 읽거나, 없으면 새로 만들어 저장(파일은 이 앱만 읽음) */
        fun loadOrCreate(dir: File): AdbKey {
            val f = File(dir, "adbkey.pk8")
            if (f.exists()) runCatching { return fromPkcs8(f.readBytes()) }
            val g = KeyPairGenerator.getInstance("RSA")
            g.initialize(2048)
            val kp = g.generateKeyPair()
            val tmp = File(dir, "adbkey.pk8.tmp")
            tmp.writeBytes(kp.private.encoded)
            if (!tmp.renameTo(f)) throw IllegalStateException("adb 키 저장 실패")
            return fromPkcs8(f.readBytes())
        }

        fun fromPkcs8(der: ByteArray): AdbKey =
            AdbKey(KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der)) as RSAPrivateCrtKey)

        /** 안드로이드 adb 공개키 구조(mincrypt RSAPublicKey): len, n0inv, n[64], rr[64], e — 전부 리틀 엔디언 */
        fun androidPublicKey(pub: RSAPublicKey): ByteArray {
            val n = pub.modulus
            require(n.bitLength() == WORDS * 32) { "2048비트 키만" }
            val r32 = BigInteger.ONE.shiftLeft(32)
            val n0inv = r32.subtract(n.mod(r32).modInverse(r32))   // -1/n[0] mod 2^32
            val rr = BigInteger.ONE.shiftLeft(WORDS * 32).modPow(BigInteger.valueOf(2), n)   // R^2 mod n
            val b = ByteBuffer.allocate(4 + 4 + WORDS * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(WORDS)
            b.putInt(n0inv.toInt())
            putWords(b, n)
            putWords(b, rr)
            b.putInt(pub.publicExponent.toInt())
            return b.array()
        }

        private fun putWords(b: ByteBuffer, v: BigInteger) {
            val mask = BigInteger.valueOf(0xffffffffL)
            for (i in 0 until WORDS) b.putInt(v.shiftRight(32 * i).and(mask).toLong().toInt())
        }
    }
}
