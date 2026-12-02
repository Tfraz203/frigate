package ai.frigate.nvr

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class PutResult(val ok: Boolean, val location: String?, val error: String?)

data class TargetHealth(
    val id: String,
    val kind: String,
    val ok: Boolean,
    val lastSuccessMs: Long?,
    val lastError: String?,
    val freeBytes: Long?,
)

interface BlobStore {
    val id: String
    val kind: String
    fun put(name: String, bytes: ByteArray): PutResult
    fun health(): TargetHealth
}

class MemoryBlobStore(override val id: String, override val kind: String = "memory") : BlobStore {
    val objects = linkedMapOf<String, ByteArray>()
    var failNext: String? = null
    var lastSuccessMs: Long? = null
    var lastError: String? = null

    override fun put(name: String, bytes: ByteArray): PutResult {
        val error = failNext
        if (error != null) {
            failNext = null
            lastError = error
            return PutResult(false, null, error)
        }
        objects[name] = bytes.copyOf()
        lastSuccessMs = System.currentTimeMillis()
        lastError = null
        return PutResult(true, "memory://$id/$name", null)
    }

    override fun health(): TargetHealth = TargetHealth(
        id, kind, lastError == null, lastSuccessMs, lastError, freeBytes = Long.MAX_VALUE,
    )
}

class FileBlobStore(override val id: String, val directory: File, override val kind: String = "file") : BlobStore {
    var lastSuccessMs: Long? = null
    var lastError: String? = null

    override fun put(name: String, bytes: ByteArray): PutResult {
        return try {
            directory.mkdirs()
            val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val dest = File(directory, safe)
            dest.writeBytes(bytes)
            lastSuccessMs = System.currentTimeMillis()
            lastError = null
            PutResult(true, dest.absolutePath, null)
        } catch (err: Exception) {
            lastError = err.message
            PutResult(false, null, err.message ?: "write failed")
        }
    }

    override fun health(): TargetHealth {
        val ok = directory.mkdirs() || directory.isDirectory
        val free = if (ok) directory.usableSpace else null
        return TargetHealth(id, kind, ok && lastError == null, lastSuccessMs, lastError, free)
    }
}

data class DualWriteReport(
    val primary: PutResult,
    val secondary: PutResult?,
    val primaryHealth: TargetHealth,
    val secondaryHealth: TargetHealth?,
) {
    val keptLocally: Boolean get() = primary.ok
    val mirrored: Boolean get() = secondary?.ok == true
}

class DualRecorder(
    val primary: BlobStore,
    val secondary: BlobStore? = null,
) {
    fun write(name: String, bytes: ByteArray): DualWriteReport {
        val first = primary.put(name, bytes)
        val second = if (secondary == null) null else try {
            secondary.put(name, bytes)
        } catch (err: Exception) {
            PutResult(false, null, err.message ?: "secondary failed")
        }
        return DualWriteReport(first, second, primary.health(), secondary?.health())
    }
}

class HttpPutBlobStore(
    override val id: String,
    private val baseUrl: String,
    private val user: String? = null,
    private val password: String? = null,
    override val kind: String = "webdav",
) : BlobStore {
    var lastSuccessMs: Long? = null
    var lastError: String? = null

    override fun put(name: String, bytes: ByteArray): PutResult {
        return try {
            val url = URL("${baseUrl.trimEnd('/')}/$name")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Content-Type", "application/octet-stream")
                if (!user.isNullOrEmpty()) {
                    val token = Base64.getEncoder().encodeToString("$user:${password.orEmpty()}".toByteArray())
                    setRequestProperty("Authorization", "Basic $token")
                }
            }
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code in 200..299) {
                lastSuccessMs = System.currentTimeMillis()
                lastError = null
                PutResult(true, url.toString(), null)
            } else {
                lastError = "HTTP $code"
                PutResult(false, null, lastError)
            }
        } catch (err: Exception) {
            lastError = err.message
            PutResult(false, null, err.message ?: "upload failed")
        }
    }

    override fun health(): TargetHealth = TargetHealth(
        id, kind, lastError == null, lastSuccessMs, lastError, freeBytes = null,
    )
}

data class FootageSegment(
    val id: String,
    val label: String?,
    val severity: Severity,
    val bytes: Long,
    val recordedAtMs: Long,
    val important: Boolean = false,
)

fun keepUntilMs(label: String?, recordedAtMs: Long, rules: List<RetentionRule>, defaultDays: Int = 1): Long {
    val specific = rules.firstOrNull { it.label != null && it.label.equals(label, ignoreCase = true) }
    val fallback = rules.firstOrNull { it.label == null }
    val days = specific?.days ?: fallback?.days ?: defaultDays
    return recordedAtMs + days.coerceAtLeast(0) * 24L * 3600L * 1000L
}

fun selectForDeletion(
    segments: List<FootageSegment>,
    nowMs: Long,
    maxBytes: Long,
    rules: List<RetentionRule>,
): List<FootageSegment> {
    val expired = segments.filter { nowMs >= keepUntilMs(it.label, it.recordedAtMs, rules) }
    val remaining = segments.filterNot { it.id in expired.map { seg -> seg.id }.toSet() }
    val used = remaining.sumOf { it.bytes }
    if (used <= maxBytes) return expired
    var over = used - maxBytes
    val doomed = mutableListOf<FootageSegment>()
    val ordered = remaining.sortedWith(
        compareBy<FootageSegment> { it.important }
            .thenBy { it.severity.ordinal }
            .thenBy { it.recordedAtMs },
    )
    for (segment in ordered) {
        if (over <= 0) break
        if (segment.important && segment.severity == Severity.URGENT) continue
        doomed.add(segment)
        over -= segment.bytes
    }
    return expired + doomed
}

fun daysOfStorageRemaining(freeBytes: Long, bytesPerDay: Long): Double {
    if (bytesPerDay <= 0) return Double.POSITIVE_INFINITY
    return freeBytes.toDouble() / bytesPerDay.toDouble()
}

fun selectForArchive(segments: List<FootageSegment>, nowMs: Long, hotDays: Int): List<FootageSegment> {
    val cutoff = nowMs - hotDays.coerceAtLeast(0) * 24L * 3600L * 1000L
    return segments.filter { it.recordedAtMs < cutoff }
}

data class EvidenceManifest(
    val camera: String,
    val atMs: Long,
    val sha256: String,
    val bytes: Int,
)

fun evidenceManifest(camera: String, atMs: Long, bytes: ByteArray): EvidenceManifest {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val hex = digest.joinToString("") { "%02x".format(it) }
    return EvidenceManifest(camera, atMs, hex, bytes.size)
}

data class S3Signature(
    val canonicalRequest: String,
    val stringToSign: String,
    val signature: String,
    val authorization: String,
)

fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

private fun hmac(key: ByteArray, data: String): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data.toByteArray(Charsets.UTF_8))
}

/**
 * AWS Signature Version 4 for a single PUT. The phone or the Pi companion can
 * upload an important clip without pulling in the full AWS SDK.
 */
fun signS3Put(
    bucket: String,
    region: String,
    objectKey: String,
    payload: ByteArray,
    accessKey: String,
    secretKey: String,
    amzDate: String,
    dateStamp: String,
    host: String = "$bucket.s3.$region.amazonaws.com",
): S3Signature {
    val payloadHash = sha256Hex(payload)
    val canonicalUri = "/" + objectKey.trimStart('/')
    val canonicalHeaders = "host:$host\nx-amz-content-sha256:$payloadHash\nx-amz-date:$amzDate\n"
    val signedHeaders = "host;x-amz-content-sha256;x-amz-date"
    val canonical = "PUT\n$canonicalUri\n\n$canonicalHeaders\n$signedHeaders\n$payloadHash"
    val scope = "$dateStamp/$region/s3/aws4_request"
    val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n${sha256Hex(canonical.toByteArray())}"
    val kDate = hmac("AWS4$secretKey".toByteArray(), dateStamp)
    val kRegion = hmac(kDate, region)
    val kService = hmac(kRegion, "s3")
    val kSigning = hmac(kService, "aws4_request")
    val signature = hmac(kSigning, stringToSign).joinToString("") { "%02x".format(it) }
    val authorization = "AWS4-HMAC-SHA256 Credential=$accessKey/$scope, SignedHeaders=$signedHeaders, Signature=$signature"
    return S3Signature(canonical, stringToSign, signature, authorization)
}

fun siteRecordingHealth(mirrors: List<MirrorStatus?>): RecordingHealth {
    if (mirrors.isEmpty() || mirrors.all { it == null }) return RecordingHealth.UNKNOWN
    val failing = mirrors.any { it == null || !it.ok }
    return if (failing) RecordingHealth.DEGRADED else RecordingHealth.OK
}

fun applyRetentionToCameras(cameras: List<ManagedCamera>, detectFps: Int): List<ManagedCamera> {
    return cameras
}

fun bulkDetectNote(cameraCount: Int, fps: Int): String {
    return "Ask each of the $cameraCount cameras to publish the detect stream at ${fps.coerceIn(1, 15)} fps. Frigate should not be the thing that invents a lower frame rate."
}
