package com.latens0x.silentcallai.models

import android.content.Context
import android.os.StatFs
import com.latens0x.silentcallai.core.AppConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ModelManager(private val context: Context) {

    private val modelsRootDir: File by lazy {
        File(context.filesDir, AppConstants.MODELS_DIR_NAME).apply { mkdirs() }
    }

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val cancelFlags = ModelId.entries.associateWith { AtomicBoolean(false) }

    private val _modelStates = MutableStateFlow<Map<ModelId, ModelState>>(emptyMap())
    val modelStates: StateFlow<Map<ModelId, ModelState>> = _modelStates.asStateFlow()

    init {
        cleanupLegacyModels()
        refreshStates()
    }

    private fun cleanupLegacyModels() {
        // Reclaim storage from legacy Zipformer ("stt"), Kokoro ("tts"), and Whisper Base ("whisper-base")
        listOf("stt", "tts", "whisper-base").forEach { legacyFolder ->
            val dir = File(modelsRootDir, legacyFolder)
            if (dir.exists()) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    fun refreshStates() {
        val updated = ModelId.entries.associateWith { id ->
            val current = _modelStates.value[id]
            if (current != null && (
                    current.status == ModelStatus.DOWNLOADING ||
                        current.status == ModelStatus.EXTRACTING ||
                        current.status == ModelStatus.VERIFYING
                    )
            ) {
                current
            } else {
                inspectDiskState(id)
            }
        }
        _modelStates.value = updated
    }

    fun areAllModelsReady(): Boolean = ModelId.entries.all { isModelReady(it) }

    fun isModelReady(id: ModelId): Boolean = inspectDiskState(id).status == ModelStatus.READY

    fun getLlmModelFile(): File? {
        val file = File(modelDir(ModelId.QWEN3_LLM), ModelId.QWEN3_LLM.primaryFilename)
        return if (file.exists() && file.length() > 100_000_000L) file else null
    }

    fun getVadModelFile(): File? {
        val file = File(modelDir(ModelId.SILERO_VAD), ModelId.SILERO_VAD.primaryFilename)
        return if (file.exists() && file.length() > 100_000L) file else null
    }

    fun getSttModelPaths(): SttModelPaths? {
        val dir = modelDir(ModelId.WHISPER_STT)
        val encoder = findFileRecursive(dir, "tiny-encoder.int8.onnx") ?: return null
        val decoder = findFileRecursive(dir, "tiny-decoder.int8.onnx") ?: return null
        val tokens = findFileRecursive(dir, "tiny-tokens.txt") ?: return null
        if (encoder.length() < 1_000_000L || decoder.length() < 1_000_000L) return null
        return SttModelPaths(
            encoderPath = encoder.absolutePath,
            decoderPath = decoder.absolutePath,
            tokensPath = tokens.absolutePath
        )
    }

    fun getTtsModelPaths(): TtsModelPaths? {
        val dir = modelDir(ModelId.PIPER_TTS)
        val model = findFileRecursive(dir, "hi_IN-pratham-medium.onnx") ?: return null
        val tokens = findFileRecursive(dir, "tokens.txt") ?: return null
        val dataDir = findDirectoryRecursive(dir, "espeak-ng-data") ?: return null
        if (model.length() < 10_000_000L || dataDir.listFiles().isNullOrEmpty()) return null
        val phontab = File(dataDir, "phontab")
        if (!phontab.exists() || phontab.length() == 0L) return null
        return TtsModelPaths(
            modelPath = model.absolutePath,
            tokensPath = tokens.absolutePath,
            dataDirPath = dataDir.absolutePath
        )
    }

    fun cancelDownload(id: ModelId) {
        cancelFlags[id]?.set(true)
    }

    fun cancelAllDownloads() {
        ModelId.entries.forEach { cancelFlags[it]?.set(true) }
    }

    suspend fun downloadAndVerifyModel(id: ModelId): Result<Unit> = withContext(Dispatchers.IO) {
        cancelFlags[id]?.set(false)
        val dir = modelDir(id).apply { mkdirs() }
        val partFile = File(dir, if (id.isTarBz2Archive) "archive.tar.bz2.part" else "${id.primaryFilename}.part")
        val targetFile = File(dir, id.primaryFilename)

        try {
            if (inspectDiskState(id).status == ModelStatus.READY) {
                refreshStates()
                return@withContext Result.success(Unit)
            }

            val existingPartBytes = if (partFile.exists()) partFile.length() else 0L
            val safetyBufferBytes = if (id.isTarBz2Archive) id.expectedSizeBytes * 2 else 150L * 1024L * 1024L
            val requiredFreeBytes = (id.expectedSizeBytes - existingPartBytes).coerceAtLeast(0L) + safetyBufferBytes
            val statFs = StatFs(modelsRootDir.absolutePath)
            if (statFs.availableBytes < requiredFreeBytes) {
                val neededGb = requiredFreeBytes / (1024f * 1024f * 1024f)
                val availGb = statFs.availableBytes / (1024f * 1024f * 1024f)
                throw IOException(
                    "Insufficient storage: need %.2f GB free, only %.2f GB available".format(neededGb, availGb)
                )
            }

            updateState(id) {
                it.copy(
                    status = ModelStatus.DOWNLOADING,
                    bytesDownloaded = existingPartBytes,
                    totalBytes = id.expectedSizeBytes,
                    progress = (existingPartBytes.toFloat() / id.expectedSizeBytes.toFloat()).coerceIn(0f, 1f),
                    errorMessage = null
                )
            }

            streamDownloadWithResume(id, partFile)

            if (id.isTarBz2Archive) {
                updateState(id) {
                    it.copy(status = ModelStatus.EXTRACTING, progress = 1f, errorMessage = null)
                }
                extractTarBz2(partFile, dir)
                partFile.delete()
            } else {
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
            }

            updateState(id) {
                it.copy(status = ModelStatus.VERIFYING, errorMessage = null)
            }

            val shaShort = verifyModelIntegrity(id)
                ?: throw IOException("Integrity check failed for ${id.displayName}")

            writeVerifiedMarker(dir, shaShort, directorySizeBytes(dir))
            refreshStates()
            Result.success(Unit)
        } catch (ce: CancellationException) {
            refreshStates()
            throw ce
        } catch (e: Exception) {
            updateState(id) {
                it.copy(
                    status = ModelStatus.FAILED,
                    errorMessage = e.message ?: "Download failed"
                )
            }
            Result.failure(e)
        }
    }

    suspend fun verifyAllModels(): Map<ModelId, Boolean> = withContext(Dispatchers.IO) {
        cleanupLegacyModels()
        val results = mutableMapOf<ModelId, Boolean>()
        for (id in ModelId.entries) {
            updateState(id) { it.copy(status = ModelStatus.VERIFYING, errorMessage = null) }
            val shaShort = verifyModelIntegrity(id)
            val ok = shaShort != null
            if (ok && shaShort != null) {
                val dir = modelDir(id)
                writeVerifiedMarker(dir, shaShort, directorySizeBytes(dir))
            }
            results[id] = ok
            _modelStates.update { current ->
                current + (id to inspectDiskState(id))
            }
        }
        results
    }

    suspend fun deleteModel(id: ModelId) = withContext(Dispatchers.IO) {
        cancelDownload(id)
        modelDir(id).deleteRecursively()
        refreshStates()
    }

    suspend fun deleteAllModels() = withContext(Dispatchers.IO) {
        cancelAllDownloads()
        ModelId.entries.forEach { modelDir(it).deleteRecursively() }
        cleanupLegacyModels()
        refreshStates()
    }

    private fun streamDownloadWithResume(id: ModelId, partFile: File) {
        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        val requestBuilder = Request.Builder()
            .url(id.downloadUrl)
            .header("User-Agent", "SilentCallAI-Android/1.0")

        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 416 && existingBytes >= id.expectedSizeBytes) {
                return
            }
            if (!response.isSuccessful && response.code != 206) {
                throw IOException("HTTP ${response.code}: ${response.message}")
            }

            val isResumed = response.code == 206
            val body = response.body ?: throw IOException("Empty response body")
            val contentLength = body.contentLength()
            val totalExpected = when {
                isResumed && contentLength > 0 -> existingBytes + contentLength
                contentLength > 0 -> contentLength
                else -> id.expectedSizeBytes
            }

            var downloaded = if (isResumed) existingBytes else 0L
            val buffer = ByteArray(64 * 1024)
            var lastUiUpdateMs = 0L

            body.byteStream().use { input ->
                FileOutputStream(partFile, isResumed).use { output ->
                    while (true) {
                        if (cancelFlags[id]?.get() == true) {
                            throw CancellationException("Download paused by user")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdateMs >= 250L || downloaded >= totalExpected) {
                            lastUiUpdateMs = now
                            val fraction = if (totalExpected > 0) {
                                (downloaded.toFloat() / totalExpected.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            updateState(id) {
                                it.copy(
                                    status = ModelStatus.DOWNLOADING,
                                    bytesDownloaded = downloaded,
                                    totalBytes = totalExpected,
                                    progress = fraction
                                )
                            }
                        }
                    }
                    output.flush()
                }
            }
        }
    }

    private fun extractTarBz2(archiveFile: File, destDir: File) {
        val destCanonical = destDir.canonicalPath
        FileInputStream(archiveFile).use { fis ->
            BufferedInputStream(fis, 64 * 1024).use { bis ->
                BZip2CompressorInputStream(bis).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        var entry = tarIn.nextEntry
                        val buffer = ByteArray(64 * 1024)
                        while (entry != null) {
                            if (entry.isSymbolicLink || entry.isLink) {
                                entry = tarIn.nextEntry
                                continue
                            }

                            val normalized = entry.name
                                .replace('\\', '/')
                                .removePrefix("./")
                                .trimStart('/')

                            // Strip top-level archive folder (e.g. sherpa-onnx-whisper-base/ or vits-piper-hi_IN-pratham-medium/)
                            val cleanName = normalized.let { name ->
                                val slashIdx = name.indexOf('/')
                                if (slashIdx > 0 && slashIdx < name.length - 1) {
                                    name.substring(slashIdx + 1)
                                } else if (slashIdx == name.length - 1) {
                                    ""
                                } else {
                                    name
                                }
                            }

                            if (cleanName.isNotEmpty() && !entry.isDirectory && !entry.name.endsWith("/")) {
                                val outFile = File(destDir, cleanName)
                                val outCanonical = outFile.canonicalPath
                                if (!outCanonical.startsWith(destCanonical + File.separator)) {
                                    throw SecurityException("Blocked invalid tar entry: ${entry.name}")
                                }
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    while (true) {
                                        val count = tarIn.read(buffer)
                                        if (count == -1) break
                                        fos.write(buffer, 0, count)
                                    }
                                }
                            } else if (entry.isDirectory && cleanName.isNotEmpty()) {
                                val outDir = File(destDir, cleanName)
                                if (outDir.canonicalPath.startsWith(destCanonical + File.separator)) {
                                    outDir.mkdirs()
                                }
                            }
                            entry = tarIn.nextEntry
                        }
                    }
                }
            }
        }
    }

    private fun verifyModelIntegrity(id: ModelId): String? {
        return when (id) {
            ModelId.QWEN3_LLM -> {
                val file = getLlmModelFile() ?: return null
                if (!hasGgufMagicHeader(file)) return null
                sha256Prefix(file)
            }
            ModelId.SILERO_VAD -> {
                val file = getVadModelFile() ?: return null
                sha256Prefix(file)
            }
            ModelId.WHISPER_STT -> {
                val paths = getSttModelPaths() ?: return null
                val enc = File(paths.encoderPath)
                sha256Prefix(enc)
            }
            ModelId.PIPER_TTS -> {
                val paths = getTtsModelPaths() ?: return null
                val model = File(paths.modelPath)
                sha256Prefix(model)
            }
        }
    }

    private fun hasGgufMagicHeader(file: File): Boolean {
        return try {
            FileInputStream(file).use { fis ->
                val magic = ByteArray(4)
                fis.read(magic) == 4 &&
                    magic[0] == 'G'.code.toByte() &&
                    magic[1] == 'G'.code.toByte() &&
                    magic[2] == 'U'.code.toByte() &&
                    magic[3] == 'F'.code.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256Prefix(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(12)
    }

    private fun inspectDiskState(id: ModelId): ModelState {
        val dir = modelDir(id)
        val ready = when (id) {
            ModelId.QWEN3_LLM -> getLlmModelFile() != null
            ModelId.SILERO_VAD -> getVadModelFile() != null
            ModelId.WHISPER_STT -> getSttModelPaths() != null
            ModelId.PIPER_TTS -> getTtsModelPaths() != null
        }

        val partFile = File(dir, if (id.isTarBz2Archive) "archive.tar.bz2.part" else "${id.primaryFilename}.part")
        val diskBytes = if (dir.exists()) directorySizeBytes(dir) else 0L
        val diskMb = diskBytes / (1024f * 1024f)
        val markerSha = readVerifiedMarker(dir)

        return if (ready) {
            ModelState(
                id = id,
                status = ModelStatus.READY,
                bytesDownloaded = id.expectedSizeBytes,
                totalBytes = id.expectedSizeBytes,
                progress = 1f,
                diskSizeMb = diskMb,
                sha256Short = markerSha
            )
        } else {
            val partialBytes = if (partFile.exists()) partFile.length() else 0L
            ModelState(
                id = id,
                status = ModelStatus.MISSING,
                bytesDownloaded = partialBytes,
                totalBytes = id.expectedSizeBytes,
                progress = if (id.expectedSizeBytes > 0) {
                    (partialBytes.toFloat() / id.expectedSizeBytes.toFloat()).coerceIn(0f, 1f)
                } else 0f,
                diskSizeMb = diskMb
            )
        }
    }

    private fun modelDir(id: ModelId): File = File(modelsRootDir, id.relativeFolder)

    private fun writeVerifiedMarker(dir: File, shaShort: String, bytes: Long) {
        runCatching {
            File(dir, ".verified").writeText("$shaShort:$bytes")
        }
    }

    private fun readVerifiedMarker(dir: File): String? {
        val marker = File(dir, ".verified")
        return if (marker.exists()) marker.readText().substringBefore(':').takeIf { it.isNotBlank() } else null
    }

    private fun directorySizeBytes(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { directorySizeBytes(it) } ?: 0L
    }

    private fun findFileRecursive(root: File, filename: String): File? {
        if (!root.exists()) return null
        val direct = File(root, filename)
        if (direct.isFile) return direct
        return root.walkTopDown().firstOrNull { it.isFile && it.name == filename }
    }

    private fun findDirectoryRecursive(root: File, dirName: String): File? {
        if (!root.exists()) return null
        val direct = File(root, dirName)
        if (direct.isDirectory) return direct
        return root.walkTopDown().firstOrNull { it.isDirectory && it.name == dirName }
    }

    private inline fun updateState(id: ModelId, transform: (ModelState) -> ModelState) {
        _modelStates.update { current ->
            val existing = current[id] ?: inspectDiskState(id)
            current + (id to transform(existing))
        }
    }
}
