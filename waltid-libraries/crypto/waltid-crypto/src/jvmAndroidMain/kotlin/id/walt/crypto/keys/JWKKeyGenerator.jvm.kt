package id.walt.crypto.keys

import com.nimbusds.jose.crypto.bc.BouncyCastleProviderSingleton
import com.nimbusds.jose.jwk.*
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.JWKGenerator
import com.nimbusds.jose.jwk.gen.OctetKeyPairGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.Base64URL
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.keys.jwk.JWKKeyCreator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.asn1.ASN1BitString
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.RSAKeyParameters
import org.bouncycastle.crypto.params.RSAPrivateCrtKeyParameters
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.crypto.util.SubjectPublicKeyInfoFactory
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.jce.ECNamedCurveTable
import org.bouncycastle.math.ec.ECCurve
import org.bouncycastle.math.ec.ECPoint
import java.io.StringReader
import java.io.StringWriter
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.text.ParseException

object JvmJWKKeyCreator : JWKKeyCreator() {

    override suspend fun generate(type: KeyType, metadata: JwkKeyMeta?): JWKKey {
        val keyGenerator: JWKGenerator<out JWK> = when (type) {
            KeyType.Ed25519 -> OctetKeyPairGenerator(Curve.Ed25519)
            KeyType.secp256r1 -> ECKeyGenerator(Curve.P_256)
            KeyType.secp384r1 -> ECKeyGenerator(Curve.P_384)
            KeyType.secp521r1 -> ECKeyGenerator(Curve.P_521)
            KeyType.secp256k1 -> ECKeyGenerator(Curve.SECP256K1)
            KeyType.RSA -> RSAKeyGenerator(metadata?.keySize ?: 2048)
            KeyType.RSA3072 -> RSAKeyGenerator(metadata?.keySize ?: 3072)
            KeyType.RSA4096 -> RSAKeyGenerator(metadata?.keySize ?: 4096)
        }.run {
            if (type == KeyType.secp256k1) {
                provider(BouncyCastleProviderSingleton.getInstance())
            } else this
        }.keyIDFromThumbprint(true)

        val jwk = keyGenerator.generate()

        return JWKKey(jwk).apply { init() }
    }

    override suspend fun importRawPublicKey(type: KeyType, rawPublicKey: ByteArray, metadata: JwkKeyMeta?): Key =
        JWKKey(
            when (type) {
                KeyType.Ed25519 -> OctetKeyPair.Builder(Curve.Ed25519, Base64URL.encode(rawPublicKey)).build()
                KeyType.secp256k1 -> ecRawToJwk(rawPublicKey, Curve.SECP256K1)
                KeyType.secp256r1 -> ecRawToJwk(rawPublicKey, Curve.P_256)
                KeyType.secp384r1 -> ecRawToJwk(rawPublicKey, Curve.P_384)
                KeyType.secp521r1 -> ecRawToJwk(rawPublicKey, Curve.P_521)
                KeyType.RSA, KeyType.RSA3072, KeyType.RSA4096 -> rawRsaToJwk(rawPublicKey)
            }
        )

    /**
     * Parse JWK with the Nimbus library, and rewrite Secp256k1 if required.
     *
     * This rewriter is required due to Microsoft Azure Key Vault not adhering to [RFC 8812 section 3.1](https://datatracker.ietf.org/doc/html/rfc8812#section-3.1)
     * and instead using a non-standard string [Azure Key Vault docs](https://learn.microsoft.com/en-us/rest/api/keyvault/keys/create-key/create-key?view=rest-keyvault-keys-7.4&tabs=HTTP#jsonwebkeycurvename)
     */
    private fun nimbusJwkParsing(jwkString: String): JWK {
        try {
            return JWK.parse(jwkString)
        } catch (e: ParseException) {
            if (e.message == "Unknown / unsupported curve: P-256K") {
                var jsonObject = Json.decodeFromString<JsonObject>(jwkString)
                if (jsonObject["crv"]?.jsonPrimitive?.content?.uppercase() == "P-256K") {
                    jsonObject = JsonObject(jsonObject.toMutableMap().apply {
                        this["crv"] = JsonPrimitive("secp256k1")
                    })
                    return JWK.parse(jsonObject.toString())
                } else throw e
            } else throw e
        }
    }

    override suspend fun importJWK(jwk: String): Result<JWKKey> =
        runCatching { JWKKey(nimbusJwkParsing(jwk)) }

    /**
     * Imports a PEM key.
     *
     * Nimbus can only build a JWK from PEM objects it is given, so for an EC or Edwards key it needs the
     * public point and fails a private-key-only PEM with "Missing PEM-encoded public key to construct
     * JWK". That is the normal output of `openssl pkcs8 -topk8` and of most key tooling, so the public
     * half is derived from the private key and appended before retrying.
     */
    override suspend fun importPEM(pem: String): Result<JWKKey> =
        runCatching { JWKKey(JWK.parseFromPEMEncodedObjects(pem)) }
            .recoverCatching { cause ->
                val completed = pem.withDerivedPublicKeyPem() ?: throw cause
                JWKKey(JWK.parseFromPEMEncodedObjects(completed))
            }

    /**
     * Returns [this] PEM with an appended SPKI PUBLIC KEY block derived from its private key, or null
     * when there is no private key to derive one from (so the original failure is the useful one).
     */
    private fun String.withDerivedPublicKeyPem(): String? {
        if (!contains("PRIVATE KEY") || contains("PUBLIC KEY")) return null
        val privateKey = PEMParser(StringReader(this)).use { parser ->
            generateSequence(parser::readObject).firstNotNullOfOrNull { it as? PrivateKeyInfo }
        } ?: return null
        val converter = JcaPEMKeyConverter().setProvider(BouncyCastleProviderSingleton.getInstance())
        val publicKey = when (val parameters = PrivateKeyFactory.createKey(privateKey)) {
            is ECPrivateKeyParameters -> ECPublicKeyParameters(
                parameters.parameters.g.multiply(parameters.d).normalize(),
                parameters.parameters,
            )

            is Ed25519PrivateKeyParameters -> parameters.generatePublicKey()
            is RSAPrivateCrtKeyParameters -> RSAKeyParameters(false, parameters.modulus, parameters.publicExponent)
            else -> return null
        }
        val spki = SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(publicKey)
        val publicPem = StringWriter().also { writer ->
            JcaPEMWriter(writer).use { it.writeObject(converter.getPublicKey(spki)) }
        }.toString()
        return "$this\n$publicPem"
    }

    private fun ecRawToJwk(rawPublicKey: ByteArray, curve: Curve): JWK {
        val bcEC = ECNamedCurveTable.getParameterSpec(curve.name).curve
        val pubKeyEcPoint = decodeRawPubKeyEcPoint(bcEC, rawPublicKey)
        return ECKey.Builder(
            curve,
            Base64URL.encode(pubKeyEcPoint.rawXCoord.encoded),
            Base64URL.encode(pubKeyEcPoint.rawYCoord.encoded),
        ).build()
    }

    private fun decodeRawPubKeyEcPoint(bcEC: ECCurve, rawEncodedPoint: ByteArray): ECPoint =
        try { //this is how an EC pub key should be encoded
            val asn1PubKeySequence = ASN1Sequence.getInstance(rawEncodedPoint)
            val subjectPublicKeyObject = asn1PubKeySequence.getObjectAt(1)
            val subjectPublicKeyBitStr = ASN1BitString.getInstance(subjectPublicKeyObject)
            bcEC.decodePoint(subjectPublicKeyBitStr.bytes)
        } catch (e: RuntimeException) {
            // Not SPKI: a raw (compressed) point can still start with a byte sequence that BouncyCastle
            // decodes as some other ASN.1 object, which surfaces as IllegalStateException instead of
            // IllegalArgumentException. Any ASN.1 failure means the input is a plain curve point.
            //and this here is so that uniresolver tests in the did library don't break :)
            bcEC.decodePoint(rawEncodedPoint)
        }

    private fun rawRsaToJwk(rawPublicKey: ByteArray): JWK {
        // Accept both PKCS#1 RSAPublicKey (SEQUENCE { n, e }, e.g. did:key) and X.509 SubjectPublicKeyInfo
        // (SEQUENCE { AlgorithmIdentifier, BIT STRING }, what PEM "PUBLIC KEY" and KMS APIs return).
        val keySequence = ASN1Sequence.getInstance(rawPublicKey).let { sequence ->
            if (sequence.getObjectAt(0) is ASN1Sequence)
                ASN1Sequence.getInstance(ASN1BitString.getInstance(sequence.getObjectAt(1)).octets)
            else sequence
        }
        val modulus = ASN1Integer.getInstance(keySequence.getObjectAt(0))
        val exp = ASN1Integer.getInstance(keySequence.getObjectAt(1))
        val keySpec = RSAPublicKeySpec(modulus.positiveValue, exp.positiveValue)
        val keyFactory = KeyFactory.getInstance("RSA", "BC")
        val recoveredPublicKey = keyFactory.generatePublic(keySpec)
        val recoveredRsaKey = recoveredPublicKey as RSAPublicKey
        return RSAKey.Builder(recoveredRsaKey).build()
    }
}
