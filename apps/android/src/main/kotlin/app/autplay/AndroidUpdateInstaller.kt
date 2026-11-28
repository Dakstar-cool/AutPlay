package app.autplay

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import app.autplay.data.network.readCancellable
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

private val assetHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
internal const val MAX_UPDATE_APK_BYTES = 128L * 1024L * 1024L

internal object AndroidUpdateInstaller {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    suspend fun download(context: Context, offer: AndroidRelease): File {
        val directory = File(context.cacheDir, "autoplay-update")
        require(directory.isDirectory || directory.mkdirs())
        val apk = File.createTempFile("autoplay-", ".apk", directory)
        try {
            var url = offer.apkUrl.toHttpUrl()
            repeat(4) {
                require(url.isHttps && url.port == 443 && url.host in assetHosts &&
                    url.username.isEmpty() && url.password.isEmpty())
                val request = Request.Builder().url(url).build()
                val redirect = client.newCall(request).readCancellable { response ->
                    if (response.isRedirect) {
                        return@readCancellable requireNotNull(url.resolve(requireNotNull(response.header("Location"))))
                    }
                    require(response.isSuccessful)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    response.body.byteStream().use { input ->
                        apk.outputStream().buffered().use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                size += count
                                require(size <= offer.apkBytes)
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    require(size == offer.apkBytes)
                    require(digest.digest().joinToString("") { "%02x".format(it) } == offer.apkSha256)
                    verifyPackage(context, apk, offer)
                    null
                }
                if (redirect == null) {
                    directory.listFiles()?.filter { it != apk }?.forEach { it.delete() }
                    return apk
                }
                url = redirect
            }
            error("Too many APK redirects")
        } catch (failure: Throwable) {
            apk.delete()
            throw failure
        }
    }

    fun installationIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Suppress("DEPRECATION")
    private fun verifyPackage(context: Context, apk: File, offer: AndroidRelease) {
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val packageManager = context.packageManager
        val installed = packageManager.getPackageInfo(context.packageName, flags)
        val candidate = requireNotNull(packageManager.getPackageArchiveInfo(apk.absolutePath, flags))
        require(candidate.packageName == installed.packageName && candidate.versionName == offer.version)
        require(candidate.code() > installed.code())
        require(candidate.signer().contentEquals(installed.signer()))
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.code(): Long =
        if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun PackageInfo.signer(): ByteArray {
        val certificates = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
        return requireNotNull(certificates?.singleOrNull()).toByteArray()
    }
}
