package com.miloco.core.server

import com.miloco.core.domain.Member
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MilocoException
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.storage.HomeSnapshot
import com.miloco.core.storage.MilocoStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Proxy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient

@Serializable
data class PersistedTlsIdentity(
    val pkcs12Base64: String,
    val keystorePassword: String,
    val certFp: String,
    val createdAtMs: Long,
) {
    override fun toString(): String =
        "PersistedTlsIdentity(certFp=$certFp, createdAtMs=$createdAtMs, pkcs12=***, password=***)"
}

data class LoadedTlsKeyMaterial(
    val keyStore: KeyStore,
    val keyAlias: String,
    val passwordChars: CharArray,
    val certificate: X509Certificate,
    val certFp: String,
)

@Serializable
data class CompanionSessionRecord(
    val sessionId: String,
    val tokenSha256: String,
    val deviceName: String,
    val memberId: String,
    val role: MemberRole,
    val isPersonalDevice: Boolean,
    val approvalPublicKeySpkiBase64: String? = null,
    val createdAtMs: Long,
)

data class AuthenticatedPrincipal(
    val sessionId: String,
    val memberId: String,
    val role: MemberRole,
    val isPersonalDevice: Boolean,
)

@Serializable
data class PairCreateRequest(
    val memberId: String = "member_owner",
    val memberDisplayName: String? = null,
    val role: MemberRole = MemberRole.MEMBER,
    val isPersonalDevice: Boolean = true,
    val advertisedHostUrl: String? = null,
    val adultPin: String? = null,
)

@Serializable
data class PairCreateResponse(
    val pairingId: String,
    val sixDigitCode: String,
    val pairingSecret: String,
    val certFp: String,
    val qrUri: String,
    val expiresAtMs: Long,
)

@Serializable
data class PairExchangeRequest(
    val pairingId: String,
    val pairingSecret: String,
    val sixDigitCode: String,
    val deviceName: String,
    val approvalPublicKeySpkiBase64: String? = null,
)

@Serializable
data class PairExchangeResponse(
    val sessionId: String,
    val bearerToken: String,
    val memberId: String,
    val role: MemberRole,
    val isPersonalDevice: Boolean,
    val homeId: String,
    val homeEpoch: Long,
    val hostInstanceId: String,
    val certFp: String,
)

@Serializable
data class CompanionSessionPublicView(
    val sessionId: String,
    val deviceName: String,
    val memberId: String,
    val role: MemberRole,
    val isPersonalDevice: Boolean,
    val createdAtMs: Long,
)

@Serializable
data class EncryptedSnapshotExportRequest(
    val passphrase: String,
    val handoverDecommission: Boolean = true,
    val adultPin: String? = null,
)

@Serializable
data class EncryptedSnapshotImportRequest(
    val passphrase: String,
    val bundle: EncryptedHomeSnapshotV2,
)

@Serializable
data class EncryptedHomeSnapshotV2(
    val version: Int = 2,
    val kdf: String = "PBKDF2WithHmacSHA256",
    val iterations: Int = PBKDF2_ITERATIONS,
    val saltBase64: String,
    val ivBase64: String,
    val ciphertextBase64: String,
    val exportedAtMs: Long,
) {
    companion object {
        const val PBKDF2_ITERATIONS = 210_000
    }
}

@Serializable
internal data class MigrationBundleV2(
    val snapshot: JsonObject,
    val tlsIdentity: PersistedTlsIdentity,
    val companionSessions: List<CompanionSessionRecord>,
    val driverMigrationKv: Map<String, String> = emptyMap(),
    val scheduledReminders: List<com.miloco.core.domain.ScheduledReminder> = emptyList(),
    val semanticWatches: List<com.miloco.core.domain.SemanticWatchRule> = emptyList(),
)

/**
 * Pure `java.security.*` RFC 5280 DER ASN.1 X.509v3 self-signed ECDSA P-256 certificate & `PKCS12` generator.
 * Zero BouncyCastle or `sun.security.*` dependencies — runs identically on OpenJDK 21 and Android ART (`API 29-35`).
 */
object SelfSignedX509Pkcs12Generator {
    private val rng = SecureRandom()
    private val utcTimeFmt = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'")
    private val genTimeFmt = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'")

    // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
    private val OID_ECDSA_WITH_SHA256 = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)

    // OID 2.5.4.3 (commonName)
    private val OID_COMMON_NAME = byteArrayOf(0x55, 0x04, 0x03)

    // OID 2.5.29.19 (basicConstraints)
    private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x55, 0x1D, 0x13)

    // OID 2.5.29.37 (extKeyUsage) & OID 1.3.6.1.5.5.7.3.1 (id-kp-serverAuth)
    private val OID_EXT_KEY_USAGE = byteArrayOf(0x55, 0x1D, 0x25)
    private val OID_KP_SERVER_AUTH = byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01)

    const val KEY_ALIAS = "miloco_host"

    fun generateIdentity(
        commonName: String = "Miloco3-HomeHost",
        nowMs: Long = System.currentTimeMillis(),
    ): PersistedTlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()

        val serialBytes = ByteArray(16).also { rng.nextBytes(it) }
        val serial = BigInteger(1, serialBytes).or(BigInteger.ONE)

        val notBefore = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs - 86_400_000L), ZoneOffset.UTC)
        val notAfter = notBefore.plusYears(10)

        val algId = derSequence(derOid(OID_ECDSA_WITH_SHA256))
        val nameDer = derSequence(
            derSet(
                derSequence(
                    derOid(OID_COMMON_NAME),
                    derUtf8String(commonName),
                ),
            ),
        )
        val validityDer = derSequence(
            derTime(notBefore),
            derTime(notAfter),
        )
        val spkiDer = kp.public.encoded

        val basicConstraintsExt = derSequence(
            derOid(OID_BASIC_CONSTRAINTS),
            derOctetString(derSequence()),
        )
        val ekuExt = derSequence(
            derOid(OID_EXT_KEY_USAGE),
            derOctetString(derSequence(derOid(OID_KP_SERVER_AUTH))),
        )
        val extensions = derTag(0xA3, derSequence(basicConstraintsExt, ekuExt))

        val tbsDer = derSequence(
            derTag(0xA0, derInteger(BigInteger.valueOf(2))), // X.509 v3
            derInteger(serial),
            algId,
            nameDer,
            validityDer,
            nameDer,
            spkiDer,
            extensions,
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(kp.private, rng)
        signer.update(tbsDer)
        val sigBytes = signer.sign()

        val certDer = derSequence(
            tbsDer,
            algId,
            derBitString(sigBytes),
        )
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        cert.verify(kp.public)

        val passwordBytes = ByteArray(18).also { rng.nextBytes(it) }
        val password = Base64.getUrlEncoder().withoutPadding().encodeToString(passwordBytes)
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry(KEY_ALIAS, kp.private, password.toCharArray(), arrayOf(cert))
        val p12Out = ByteArrayOutputStream()
        ks.store(p12Out, password.toCharArray())

        return PersistedTlsIdentity(
            pkcs12Base64 = Base64.getEncoder().encodeToString(p12Out.toByteArray()),
            keystorePassword = password,
            certFp = spkiSha256Hex(cert),
            createdAtMs = nowMs,
        )
    }

    fun loadKeyMaterial(identity: PersistedTlsIdentity): LoadedTlsKeyMaterial {
        val p12Bytes = Base64.getDecoder().decode(identity.pkcs12Base64)
        val pwChars = identity.keystorePassword.toCharArray()
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(ByteArrayInputStream(p12Bytes), pwChars)
        val cert = ks.getCertificate(KEY_ALIAS) as? X509Certificate
            ?: error("PKCS12 keystore 缺少 '$KEY_ALIAS' X.509 证书")
        val actualFp = spkiSha256Hex(cert)
        check(actualFp.equals(identity.certFp, ignoreCase = true)) {
            "TLS 证书公钥指纹不匹配: expected=${identity.certFp}, actual=$actualFp"
        }
        return LoadedTlsKeyMaterial(
            keyStore = ks,
            keyAlias = KEY_ALIAS,
            passwordChars = pwChars,
            certificate = cert,
            certFp = actualFp,
        )
    }

    fun spkiSha256Bytes(cert: X509Certificate): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)

    fun spkiSha256Hex(cert: X509Certificate): String =
        spkiSha256Bytes(cert).joinToString("") { "%02x".format(it) }

    private fun derTime(zdt: ZonedDateTime): ByteArray {
        return if (zdt.year < 2050) {
            derTag(0x17, utcTimeFmt.format(zdt).toByteArray(StandardCharsets.US_ASCII))
        } else {
            derTag(0x18, genTimeFmt.format(zdt).toByteArray(StandardCharsets.US_ASCII))
        }
    }

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())
    private fun derOid(encodedOidBody: ByteArray): ByteArray = derTag(0x06, encodedOidBody)
    private fun derUtf8String(text: String): ByteArray = derTag(0x0C, text.toByteArray(StandardCharsets.UTF_8))
    private fun derOctetString(inner: ByteArray): ByteArray = derTag(0x04, inner)
    private fun derBitString(bits: ByteArray): ByteArray {
        val out = ByteArray(bits.size + 1)
        out[0] = 0x00 // 0 unused bits
        System.arraycopy(bits, 0, out, 1, bits.size)
        return derTag(0x03, out)
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray = derTag(0x30, concat(*elements))
    private fun derSet(vararg elements: ByteArray): ByteArray = derTag(0x31, concat(*elements))

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val total = chunks.sumOf { it.size }
        val out = ByteArrayOutputStream(total)
        for (c in chunks) out.write(c)
        return out.toByteArray()
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        if (len < 128) {
            out.write(len)
        } else {
            val lenBytes = ArrayList<Int>(4)
            var rem = len
            while (rem > 0) {
                lenBytes.add(0, rem and 0xFF)
                rem = rem ushr 8
            }
            out.write(0x80 or lenBytes.size)
            for (b in lenBytes) out.write(b)
        }
        out.write(content)
        return out.toByteArray()
    }
}

/**
 * Manages the Host's persistent `PKCS12` TLS identity, paired Companion device sessions (stored strictly as
 * SHA-256 token hashes), short-lived QR/6-digit pairing challenges with 5-attempt lockout, SPKI-pinned
 * `OkHttpClient` construction, and `AES-256-GCM` whole-home migration bundles (`EncryptedHomeSnapshotV2`).
 */
class HostSecurityManager(
    private val store: MilocoStore,
    @Suppress("UNUSED_PARAMETER")
    mcpTokenRegistry: McpTokenRegistry? = null,
    private val secretSealer: (String) -> String = { it },
    private val secretUnsealer: (String) -> String = { it },
) {
    private data class ActivePairingChallenge(
        val pairingId: String,
        val sixDigitCode: String,
        val pairingSecret: String,
        val memberId: String,
        val role: MemberRole,
        val isPersonalDevice: Boolean,
        val expiresAtMs: Long,
        var failedAttempts: Int = 0,
    )

    private val mutex = Mutex()
    private val rng = SecureRandom()
    private val sessions = ConcurrentHashMap<String, CompanionSessionRecord>()
    private val pairingChallenges = ConcurrentHashMap<String, ActivePairingChallenge>()
    private val activeWsClosers = ConcurrentHashMap<String, MutableSet<suspend () -> Unit>>()

    /** Ephemeral in-memory loopback admin token for the Host APK's own local UI/runtime calls. */
    val localHostAdminBearerToken: String = McpTokenRegistry.generateRandomToken("mlc_host_local_")
    private val localHostAdminTokenHashBytes: ByteArray = sha256Bytes(localHostAdminBearerToken)

    @Volatile
    private var tlsIdentity: PersistedTlsIdentity? = null

    @Volatile
    private var sessionsLoaded: Boolean = false

    private suspend fun ensureSessionsLoadedUnlocked() {
        if (sessionsLoaded) return
        val savedSessions = store.getKv<List<CompanionSessionRecord>>(KV_COMPANION_SESSIONS).orEmpty()
        sessions.clear()
        for (s in savedSessions) {
            sessions[s.sessionId] = s
        }
        sessionsLoaded = true
    }

    suspend fun ensureSessionsLoaded() = mutex.withLock {
        ensureSessionsLoadedUnlocked()
    }

    suspend fun ensureInitialized(nowMs: Long = System.currentTimeMillis()): LoadedTlsKeyMaterial = mutex.withLock {
        val effectiveTls = loadOrGenerateTlsUnlocked(nowMs)
        tlsIdentity = effectiveTls
        sessionsLoaded = false
        ensureSessionsLoadedUnlocked()
        SelfSignedX509Pkcs12Generator.loadKeyMaterial(effectiveTls)
    }

    suspend fun currentCertFingerprint(nowMs: Long = System.currentTimeMillis()): String {
        tlsIdentity?.let { return it.certFp }
        return ensureInitialized(nowMs).certFp
    }

    /**
     * Authenticates `/api/...` and `/ws` Bearer tokens strictly against paired Companion device sessions
     * and the Host's internal loopback token. External `/mcp` tokens are intentionally NOT accepted here
     * so external MCP assistants remain strictly confined to the 3 bounded `/mcp` tools!
     */
    fun authenticateBearerHeader(authHeader: String?): AuthenticatedPrincipal? {
        if (authHeader.isNullOrBlank() || !authHeader.startsWith("Bearer ", ignoreCase = true)) {
            return null
        }
        val rawToken = authHeader.substringAfter(' ').trim()
        if (rawToken.isEmpty()) return null

        val candidateHashBytes = sha256Bytes(rawToken)
        if (MessageDigest.isEqual(candidateHashBytes, localHostAdminTokenHashBytes)) {
            return AuthenticatedPrincipal(
                sessionId = "local_host_loopback",
                memberId = "member_owner",
                role = MemberRole.ADMIN,
                isPersonalDevice = false,
            )
        }

        val candidateHex = bytesToHex(candidateHashBytes)
        for (rec in sessions.values) {
            if (constantTimeHexEquals(candidateHex, rec.tokenSha256)) {
                return AuthenticatedPrincipal(
                    sessionId = rec.sessionId,
                    memberId = rec.memberId,
                    role = rec.role,
                    isPersonalDevice = rec.isPersonalDevice,
                )
            }
        }
        return null
    }

    fun isSessionActive(sessionId: String): Boolean {
        if (sessionId == "local_host_loopback" || sessionId == "loopback_unauth_compat") return true
        return sessions.containsKey(sessionId)
    }

    fun registerWebSocketCloser(sessionId: String, closer: suspend () -> Unit) {
        val set = activeWsClosers.getOrPut(sessionId) { ConcurrentHashMap.newKeySet() }
        set.add(closer)
    }

    fun unregisterWebSocketCloser(sessionId: String, closer: suspend () -> Unit) {
        activeWsClosers[sessionId]?.remove(closer)
    }

    /**
     * Verifies a per-action ECDSA P-256 signature (`SHA256withECDSA`) over `"APPROVE|<approvalToken>|<sessionId>"`
     * produced by the paired personal phone's biometric-bound approval private key.
     */
    fun verifyPersonalApprovalSignature(
        sessionId: String,
        approvalToken: String,
        biometricSignatureBase64: String?,
    ): Boolean {
        if (biometricSignatureBase64.isNullOrBlank()) return false
        val rec = sessions[sessionId] ?: return false
        if (!rec.isPersonalDevice || !rec.role.canApproveIrreversible) return false
        val pubKeySpkiB64 = rec.approvalPublicKeySpkiBase64 ?: return false

        return runCatching {
            val spkiBytes = Base64.getDecoder().decode(pubKeySpkiB64.trim())
            val sigBytes = Base64.getDecoder().decode(biometricSignatureBase64.trim())
            val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiBytes))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(pubKey)
            verifier.update(buildApprovalSigningPayload(approvalToken, sessionId))
            verifier.verify(sigBytes)
        }.getOrDefault(false)
    }

    suspend fun createPairingChallenge(
        request: PairCreateRequest,
        engine: MilocoEngine,
        nowMs: Long = System.currentTimeMillis(),
    ): PairCreateResponse = mutex.withLock {
        engine.verifyAdultPinIfConfigured(request.adultPin, "create_pairing_challenge")
        val cleanMemberId = request.memberId.trim()
        require(cleanMemberId.isNotEmpty()) { "memberId 不能为空" }
        val world = engine.worldSummary()
        val existingMember = world.roster.findMember(cleanMemberId)
        val member = if (existingMember != null) {
            if (request.role == MemberRole.ADMIN && existingMember.role != MemberRole.ADMIN) {
                throw IllegalArgumentException("成员 '${existingMember.id}' 名册角色为 ${existingMember.role}，不可越权签发 ADMIN 配对凭证")
            }
            existingMember
        } else {
            val created = Member(
                id = cleanMemberId,
                name = request.memberDisplayName?.trim()?.ifEmpty { null } ?: cleanMemberId,
                role = request.role,
            )
            engine.upsertRosterMember(created)
            created
        }
        val effectiveRole = minRole(member.role, request.role)

        pairingChallenges.entries.removeIf { (_, ch) -> ch.expiresAtMs <= nowMs }
        val pairingId = "pair_" + randomHex(8)
        val sixDigit = "%06d".format(rng.nextInt(1_000_000))
        val secret = randomHex(16)
        val expiresAt = nowMs + 180_000L
        val fp = tlsIdentity?.certFp ?: ensureUnlockedTls(nowMs).certFp

        pairingChallenges[pairingId] = ActivePairingChallenge(
            pairingId = pairingId,
            sixDigitCode = sixDigit,
            pairingSecret = secret,
            memberId = member.id,
            role = effectiveRole,
            isPersonalDevice = request.isPersonalDevice,
            expiresAtMs = expiresAt,
        )

        val hostParam = request.advertisedHostUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { "&host=${URLEncoder.encode(it, StandardCharsets.UTF_8.name())}" }
            .orEmpty()
        val qrUri = "miloco://pair?pid=$pairingId&code=$sixDigit&secret=$secret&fp=$fp$hostParam"
        PairCreateResponse(
            pairingId = pairingId,
            sixDigitCode = sixDigit,
            pairingSecret = secret,
            certFp = fp,
            qrUri = qrUri,
            expiresAtMs = expiresAt,
        )
    }

    suspend fun exchangePairingChallenge(
        request: PairExchangeRequest,
        engine: MilocoEngine,
        nowMs: Long = System.currentTimeMillis(),
    ): PairExchangeResponse = mutex.withLock {
        val ch = pairingChallenges[request.pairingId.trim()]
            ?: throw MilocoException.StaleApproval("配对会话不存在、已使用或已超过 180s 有效期")
        if (nowMs >= ch.expiresAtMs) {
            pairingChallenges.remove(ch.pairingId)
            throw MilocoException.StaleApproval("配对二维码已过期，请在主机重新生成")
        }

        val codeOk = constantTimeUtf8Equals(request.sixDigitCode.trim(), ch.sixDigitCode)
        val secretOk = constantTimeUtf8Equals(request.pairingSecret.trim(), ch.pairingSecret)
        if (!codeOk || !secretOk) {
            ch.failedAttempts += 1
            if (ch.failedAttempts >= MAX_PAIRING_ATTEMPTS) {
                pairingChallenges.remove(ch.pairingId)
                throw MilocoException.StaleApproval("配对验证码连续错误达到上限，配对码已立即作废")
            }
            throw MilocoException.IrreversibleApprovalRequired("pairing", "code", "配对码或握手密钥校验失败")
        }

        // One-time use: consume immediately upon match!
        pairingChallenges.remove(ch.pairingId)

        val rawBearer = McpTokenRegistry.generateRandomToken("mlc_comp_")
        val sessionId = "sess_" + randomHex(8)
        val cleanDeviceName = request.deviceName.trim().ifEmpty { "Companion-Phone" }.take(64)
        val validatedPubKey = request.approvalPublicKeySpkiBase64?.trim()?.takeIf { it.isNotEmpty() }?.also { b64 ->
            val spki = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                ?: throw IllegalArgumentException("approvalPublicKeySpkiBase64 不是有效的 Base64")
            runCatching { KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)) }
                .getOrElse { throw IllegalArgumentException("approvalPublicKeySpkiBase64 不是有效的 EC P-256 公钥") }
        }
        val rec = CompanionSessionRecord(
            sessionId = sessionId,
            tokenSha256 = MilocoStore.sha256Hex(rawBearer),
            deviceName = cleanDeviceName,
            memberId = ch.memberId,
            role = ch.role,
            isPersonalDevice = ch.isPersonalDevice,
            approvalPublicKeySpkiBase64 = validatedPubKey,
            createdAtMs = nowMs,
        )
        sessions[sessionId] = rec
        persistSessionsUnlocked()

        val world = engine.worldSummary()
        val fp = tlsIdentity?.certFp ?: ensureUnlockedTls(nowMs).certFp
        PairExchangeResponse(
            sessionId = sessionId,
            bearerToken = rawBearer,
            memberId = rec.memberId,
            role = rec.role,
            isPersonalDevice = rec.isPersonalDevice,
            homeId = world.topology.homeId,
            homeEpoch = world.homeEpoch,
            hostInstanceId = world.hostInstanceId,
            certFp = fp,
        )
    }

    /**
     * Issues a revocable browser session token stored in `HttpOnly; SameSite=Lax` cookie `miloco_sid`.
     */
    suspend fun issueWebBrowserSession(
        deviceName: String = "Web-Browser",
        memberId: String = "member_owner",
        role: MemberRole = MemberRole.ADMIN,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<String, String> = mutex.withLock {
        ensureSessionsLoadedUnlocked()
        val rawToken = McpTokenRegistry.generateRandomToken("mlc_web_")
        val sessionId = "web_" + randomHex(8)
        val rec = CompanionSessionRecord(
            sessionId = sessionId,
            tokenSha256 = MilocoStore.sha256Hex(rawToken),
            deviceName = deviceName.take(64),
            memberId = memberId,
            role = role,
            isPersonalDevice = false,
            createdAtMs = nowMs,
        )
        sessions[sessionId] = rec
        persistSessionsUnlocked()
        sessionId to rawToken
    }

    fun listCompanionSessions(): List<CompanionSessionPublicView> =
        sessions.values.sortedByDescending { it.createdAtMs }.map {
            CompanionSessionPublicView(
                sessionId = it.sessionId,
                deviceName = it.deviceName,
                memberId = it.memberId,
                role = it.role,
                isPersonalDevice = it.isPersonalDevice,
                createdAtMs = it.createdAtMs,
            )
        }

    suspend fun revokeCompanionSession(sessionId: String): Boolean {
        val closersToRun: List<suspend () -> Unit>
        val removed = mutex.withLock {
            val wasPresent = sessions.remove(sessionId) != null
            if (wasPresent) {
                persistSessionsUnlocked()
            }
            closersToRun = activeWsClosers.remove(sessionId)?.toList().orEmpty()
            wasPresent
        }
        for (closer in closersToRun) {
            runCatching { closer() }
        }
        return removed
    }

    /**
     * Exports a password-encrypted (`AES-256-GCM` + `PBKDF2-HMAC-SHA256`) whole-home v2 migration bundle
     * containing `HomeSnapshot` + `PKCS12` TLS identity (`cert_fp` continuity!) + paired companion sessions
     * + encrypted real-device driver credentials (`MIoT` / `Home Assistant` / `LAN targets`).
     */
    suspend fun exportEncryptedSnapshotV2(
        engine: MilocoEngine,
        passphrase: String,
        handoverDecommission: Boolean = true,
        adultPin: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): EncryptedHomeSnapshotV2 = mutex.withLock {
        engine.verifyAdultPinIfConfigured(adultPin, "export_encrypted_snapshot_v2")
        require(passphrase.length >= 8) { "整家搬家加密口令至少需要 8 位字符" }
        val activeTls = tlsIdentity ?: loadOrGenerateTlsUnlocked(nowMs)
        val driverKv = LinkedHashMap<String, String>()
        for (k in MIGRATED_DRIVER_KV_KEYS) {
            store.getKvRaw(k)?.let { driverKv[k] = it }
        }
        val snapshot = engine.exportSnapshot(handoverDecommission = handoverDecommission, nowMs = nowMs)
        val bundle = MigrationBundleV2(
            snapshot = MilocoStore.json.encodeToJsonElement(HomeSnapshot.serializer(), snapshot).jsonObject,
            tlsIdentity = activeTls,
            companionSessions = sessions.values.sortedBy { it.sessionId },
            driverMigrationKv = driverKv,
            scheduledReminders = store.listScheduledReminders(),
            semanticWatches = store.listSemanticWatches(),
        )
        val plaintext = MilocoStore.json.encodeToString(MigrationBundleV2.serializer(), bundle)
            .toByteArray(StandardCharsets.UTF_8)

        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val aesKey = deriveAes256Key(passphrase, salt, EncryptedHomeSnapshotV2.PBKDF2_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext)

        EncryptedHomeSnapshotV2(
            saltBase64 = Base64.getEncoder().encodeToString(salt),
            ivBase64 = Base64.getEncoder().encodeToString(iv),
            ciphertextBase64 = Base64.getEncoder().encodeToString(ciphertext),
            exportedAtMs = nowMs,
        )
    }

    /**
     * Decrypts, authenticates, and atomically imports an `AES-256-GCM` whole-home v2 migration bundle,
     * preserving the Host's `cert_fp` and paired companion device table so family phones reconnect seamlessly!
     */
    suspend fun importEncryptedSnapshotV2(
        engine: MilocoEngine,
        encrypted: EncryptedHomeSnapshotV2,
        passphrase: String,
        onTlsIdentityInherited: ((LoadedTlsKeyMaterial) -> Unit)? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) = mutex.withLock {
        if (encrypted.version != 2) {
            throw MilocoException.InvalidSnapshot("不支持的加密快照版本: v${encrypted.version}")
        }
        val salt = runCatching { Base64.getDecoder().decode(encrypted.saltBase64) }.getOrNull()
            ?: throw MilocoException.InvalidSnapshot("加密快照 salt Base64 损坏")
        val iv = runCatching { Base64.getDecoder().decode(encrypted.ivBase64) }.getOrNull()
            ?: throw MilocoException.InvalidSnapshot("加密快照 IV Base64 损坏")
        val ciphertext = runCatching { Base64.getDecoder().decode(encrypted.ciphertextBase64) }.getOrNull()
            ?: throw MilocoException.InvalidSnapshot("加密快照密文 Base64 损坏")

        val plaintextBytes = try {
            val aesKey = deriveAes256Key(passphrase, salt, encrypted.iterations.coerceIn(50_000, 1_000_000))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
            cipher.doFinal(ciphertext)
        } catch (_: Throwable) {
            throw MilocoException.InvalidSnapshot("搬家加密口令错误或 AES-256-GCM 完整性校验失败")
        }

        val rawBundle = try {
            MilocoStore.json.parseToJsonElement(String(plaintextBytes, StandardCharsets.UTF_8)) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw MilocoException.InvalidSnapshot("加密快照内部 JSON 格式无效")
        val rawSnapshot = rawBundle["snapshot"] as? JsonObject
            ?: throw MilocoException.InvalidSnapshot("加密快照缺少家庭快照")
        val verified = MilocoStore.decodeVerifiedSnapshot(rawSnapshot)
        val bundle = try {
            MilocoStore.json.decodeFromJsonElement(MigrationBundleV2.serializer(), rawBundle)
        } catch (_: IllegalArgumentException) {
            throw MilocoException.InvalidSnapshot("加密快照内部内容格式无效")
        }

        // Validate the inherited PKCS12 TLS keypair before committing the verified snapshot.
        val loadedTls = try {
            SelfSignedX509Pkcs12Generator.loadKeyMaterial(bundle.tlsIdentity)
        } catch (e: Throwable) {
            throw MilocoException.InvalidSnapshot("迁移包中的 TLS 密钥库无效: ${e.message}")
        }
        // Commit household snapshot + sealed TLS identity + companion sessions + real driver configs
        // inside ONE single atomic SQLite transaction!
        val sealedTlsRaw = sealTlsToRawJson(bundle.tlsIdentity)
        val sessionsRaw = MilocoStore.json.encodeToString(bundle.companionSessions.sortedBy { it.sessionId })
        val atomicKv = LinkedHashMap<String, String>().apply {
            put(KV_TLS_IDENTITY, sealedTlsRaw)
            put(KV_COMPANION_SESSIONS, sessionsRaw)
            putAll(bundle.driverMigrationKv.filterKeys { it in MIGRATED_DRIVER_KV_KEYS })
        }
        val absentDriverKeys = MIGRATED_DRIVER_KV_KEYS - bundle.driverMigrationKv.keys

        engine.importSnapshot(
            snapshot = verified.snapshot,
            extraKvRaw = atomicKv,
            extraKvDeletes = absentDriverKeys,
            scheduledReminders = bundle.scheduledReminders,
            semanticWatches = bundle.semanticWatches,
            nowMs = nowMs,
            legacyMaskedCameraIds = verified.legacyMaskedCameraIds,
        )
        tlsIdentity = bundle.tlsIdentity
        sessions.clear()
        for (s in bundle.companionSessions) {
            sessions[s.sessionId] = s
        }
        onTlsIdentityInherited?.invoke(loadedTls)
    }

    private suspend fun ensureUnlockedTls(nowMs: Long): PersistedTlsIdentity = loadOrGenerateTlsUnlocked(nowMs)

    private suspend fun loadOrGenerateTlsUnlocked(nowMs: Long): PersistedTlsIdentity {
        val rawStored = store.getKvRaw(KV_TLS_IDENTITY)
        if (rawStored != null) {
            val unsealedJson = runCatching { secretUnsealer(rawStored) }.getOrDefault(rawStored)
            val decoded = runCatching {
                MilocoStore.json.decodeFromString(PersistedTlsIdentity.serializer(), unsealedJson)
            }.getOrNull()
            if (decoded != null) {
                return decoded
            }
        }
        return SelfSignedX509Pkcs12Generator.generateIdentity(nowMs = nowMs).also { generated ->
            store.setKvRaw(KV_TLS_IDENTITY, sealTlsToRawJson(generated))
            tlsIdentity = generated
        }
    }

    private fun sealTlsToRawJson(identity: PersistedTlsIdentity): String {
        val plainJson = MilocoStore.json.encodeToString(PersistedTlsIdentity.serializer(), identity)
        return secretSealer(plainJson)
    }

    private suspend fun persistSessionsUnlocked() {
        store.setKv(KV_COMPANION_SESSIONS, sessions.values.sortedBy { it.sessionId })
    }

    private fun randomHex(byteLen: Int): String {
        val b = ByteArray(byteLen).also { rng.nextBytes(it) }
        return bytesToHex(b)
    }

    private fun minRole(a: MemberRole, b: MemberRole): MemberRole {
        fun rank(r: MemberRole) = when (r) {
            MemberRole.ADMIN -> 3
            MemberRole.MEMBER -> 2
            MemberRole.CHILD -> 1
            MemberRole.GUEST -> 0
        }
        return if (rank(a) <= rank(b)) a else b
    }

    companion object {
        private const val KV_TLS_IDENTITY = "host_tls_identity"
        private const val KV_COMPANION_SESSIONS = "companion_sessions"
        private const val MAX_PAIRING_ATTEMPTS = 5
        private val MIGRATED_DRIVER_KV_KEYS = setOf(
            "active_driver_kind",
            "miot_xiaomi_creds",
            "miot_ha_config",
            "miot_lan_targets",
            "miot_spec_cache",
            "miot_spec_cache_v2",
            "miot_spec_cache_v3",
            "miot_model_urn_cache",
            "real_driver_cached_devices",
            "real_driver_cached_rooms",
            "real_driver_cached_homes",
            "real_driver_cached_scenes",
            "household_profile_v1",
            "lan_camera_snapshot_urls",
        )

        fun buildApprovalSigningPayload(approvalToken: String, sessionId: String): ByteArray =
            "APPROVE|${approvalToken.trim()}|${sessionId.trim()}".toByteArray(StandardCharsets.UTF_8)

        /**
         * Builds a pure Kotlin `OkHttpClient` pinned strictly to the Home Host's SPKI SHA-256 fingerprint (`certFp`).
         * Works seamlessly across LAN IPs, mDNS `.local`, and Tailscale IPs while hard-rejecting any MITM certificate!
         */
        fun buildPinnedOkHttpClient(
            expectedCertFpHex: String,
            connectTimeoutSecs: Long = 6,
            readTimeoutSecs: Long = 20,
        ): OkHttpClient {
            val cleanFp = expectedCertFpHex.trim().lowercase()
            require(cleanFp.length == 64 && cleanFp.all { it in '0'..'9' || it in 'a'..'f' }) {
                "无效的主机公钥指纹 cert_fp（须为 64 位十六进制 SHA-256）"
            }
            val expectedFpBytes = hexToBytes(cleanFp)

            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    throw CertificateException("Client certificate authentication not used")
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull()
                        ?: throw CertificateException("TLS 握手未返回服务端证书")
                    leaf.checkValidity()
                    val actualFp = SelfSignedX509Pkcs12Generator.spkiSha256Bytes(leaf)
                    if (!MessageDigest.isEqual(actualFp, expectedFpBytes)) {
                        throw CertificateException(
                            "主机 TLS 证书公钥指纹钉扎校验失败！预期=$cleanFp，实际=${bytesToHex(actualFp)}",
                        )
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }

            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf(trustManager), SecureRandom())

            val hostnameVerifier = HostnameVerifier { _, session ->
                val peerLeaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                    ?: return@HostnameVerifier false
                val actualFp = SelfSignedX509Pkcs12Generator.spkiSha256Bytes(peerLeaf)
                MessageDigest.isEqual(actualFp, expectedFpBytes)
            }

            return OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                .hostnameVerifier(hostnameVerifier)
                .connectTimeout(connectTimeoutSecs, TimeUnit.SECONDS)
                .readTimeout(readTimeoutSecs, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        private fun deriveAes256Key(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
            val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
            val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val keyBytes = skf.generateSecret(spec).encoded
            spec.clearPassword()
            return SecretKeySpec(keyBytes, "AES")
        }

        private fun sha256Bytes(text: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))

        private fun constantTimeUtf8Equals(a: String, b: String): Boolean =
            MessageDigest.isEqual(sha256Bytes(a), sha256Bytes(b))

        private fun constantTimeHexEquals(aHex: String, bHex: String): Boolean =
            MessageDigest.isEqual(
                aHex.lowercase().toByteArray(StandardCharsets.US_ASCII),
                bHex.lowercase().toByteArray(StandardCharsets.US_ASCII),
            )

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }
    }
}
