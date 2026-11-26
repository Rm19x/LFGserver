package com.rm19x.langallery1901

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.ThumbnailUtils
import android.net.ConnectivityManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ServerService : Service() {

    companion object {
        const val PORT = 1901
        const val CHANNEL_ID = "lan_server_1901_channel"
        const val ALERT_CHANNEL_ID = "lan_server_1901_alert"
        const val NOTIFICATION_ID = 1901
        const val PIN_CODE = "1919"
        const val TRASH_FOLDER_NAME = "trashbyramdanganteng"
        private const val TAG = "ServerService1901"
        private const val SESSION_COOKIE_NAME = "rm19_sess_1901"
    }

    private data class TelemetrySample(
        val timeLabel: String,
        val batteryPct: Int,
        val tempC: Float
    )

    private val isRunning = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var clientExecutor: ExecutorService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var sessionToken: String

    private val thumbPermit = Semaphore(3, true)
    private val telemetryHistory = ConcurrentLinkedQueue<TelemetrySample>()
    private var lastAnnouncement: String = ""
    private var lastAnnouncementAt: String = ""
    private var lastKnownIp: String = "0.0.0.0"

    private val networkReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                val currentIp = getLocalIpAddress()
                if (currentIp != lastKnownIp) {
                    lastKnownIp = currentIp
                    recordTelemetrySample()
                    updateNotification(currentIp)
                    Log.i(TAG, "Perubahan jaringan/IP terdeteksi: $currentIp")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error networkReceiver: ${e.message}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            installCrashGuard()
            sessionToken = generateSessionToken()
            createNotificationChannels()
            ensureTrashFolderExists()
            acquireWakeLockSafe()
            lastKnownIp = getLocalIpAddress()
            recordTelemetrySample()
            registerNetworkWatchers()
        } catch (e: Exception) {
            Log.e(TAG, "Error onCreate: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            lastKnownIp = getLocalIpAddress()
            recordTelemetrySample()
            acquireWakeLockSafe()
            startForeground(NOTIFICATION_ID, buildNotification(lastKnownIp))

            if (isRunning.compareAndSet(false, true)) {
                clientExecutor = Executors.newCachedThreadPool { runnable ->
                    Thread(runnable).apply {
                        isDaemon = true
                        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { t, ex ->
                            Log.e(TAG, "Uncaught error di worker ${t.name}: ${ex.message}")
                        }
                    }
                }
                Thread({
                    runServerLoop()
                }, "LanServer1901-Accept").apply {
                    isDaemon = true
                    uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { t, ex ->
                        Log.e(TAG, "Uncaught error di accept loop ${t.name}: ${ex.message}")
                        isRunning.set(false)
                    }
                    start()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error onStartCommand: ${e.message}")
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning.set(false)
        try {
            unregisterReceiver(networkReceiver)
        } catch (_: Exception) {
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            clientExecutor?.shutdownNow()
        } catch (_: Exception) {
        }
        clientExecutor = null
        releaseWakeLockSafe()
        super.onDestroy()
    }

    private fun installCrashGuard() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Crash dicegah pada thread ${thread.name}: ${throwable.message}", throwable)
            try {
                if (isRunning.get() && (serverSocket == null || serverSocket?.isClosed == true)) {
                    Thread({ runServerLoop() }, "LanServer1901-Recover").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (_: Exception) {
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun acquireWakeLockSafe() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:WakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(6 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock tidak tersedia: ${e.message}")
        }
    }

    private fun releaseWakeLockSafe() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun registerNetworkWatchers() {
        try {
            val filter = IntentFilter().apply {
                @Suppress("DEPRECATION")
                addAction(ConnectivityManager.CONNECTIVITY_ACTION)
                addAction("android.net.wifi.WIFI_STATE_CHANGED")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(networkReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(networkReceiver, filter)
            }
        } catch (_: Exception) {
        }
    }

    private fun generateSessionToken(): String {
        val raw = "$PIN_CODE:${android.os.Process.myPid()}:${System.nanoTime()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val mainChannel = NotificationChannel(
                CHANNEL_ID,
                "LAN Server :1901",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Server lokal file & galeri di port 1901"
            }
            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Pengumuman Layar :1901",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Pesan pengumuman jarak jauh ke HP #2"
            }
            nm.createNotificationChannel(mainChannel)
            nm.createNotificationChannel(alertChannel)
        }
    }

    private fun buildNotification(ip: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LAN Server :1901 Aktif (PIN $PIN_CODE)")
            .setContentText("http://$ip:$PORT • Sampah: /$TRASH_FOLDER_NAME")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(ip: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(ip))
        } catch (_: Exception) {
        }
    }

    private fun getRootStorageDir(): File = Environment.getExternalStorageDirectory()

    private fun getTrashDir(): File = File(getRootStorageDir(), TRASH_FOLDER_NAME)

    private fun ensureTrashFolderExists(): File {
        val trash = getTrashDir()
        if (!trash.exists()) {
            trash.mkdirs()
        }
        return trash
    }

    private fun resolveSafeStorageFile(relOrFullPath: String): File? {
        return try {
            val root = getRootStorageDir().canonicalFile
            val cleaned = relOrFullPath
                .replace('\\', '/')
                .trim()
                .removePrefix("/")

            val target = if (cleaned.isEmpty()) {
                root
            } else if (cleaned.startsWith(root.path.replace('\\', '/').removePrefix("/"))) {
                File("/$cleaned").canonicalFile
            } else {
                File(root, cleaned).canonicalFile
            }

            val rootPath = root.path
            val targetPath = target.path
            if (targetPath != rootPath && !targetPath.startsWith("$rootPath${File.separator}")) {
                return null
            }
            target
        } catch (_: Exception) {
            null
        }
    }

    private fun toRelativePath(file: File): String {
        return try {
            val rootPath = getRootStorageDir().canonicalFile.path
            val targetPath = file.canonicalFile.path
            if (targetPath == rootPath) ""
            else targetPath.removePrefix(rootPath).removePrefix(File.separator).replace('\\', '/')
        } catch (_: Exception) {
            file.name
        }
    }

    private fun runServerLoop() {
        try {
            val socket = ServerSocket(PORT).apply {
                reuseAddress = true
            }
            serverSocket = socket
            Log.i(TAG, "Server berjalan di port $PORT")

            while (isRunning.get() && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    clientExecutor?.execute {
                        handleClientSafe(client)
                    }
                } catch (e: IOException) {
                    if (isRunning.get()) {
                        Log.w(TAG, "Error accept socket: ${e.message}")
                        Thread.sleep(250)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error tak terduga accept loop: ${e.message}")
                    Thread.sleep(250)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gagal membuka port $PORT: ${e.message}")
        } finally {
            isRunning.set(false)
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private fun handleClientSafe(socket: Socket) {
        try {
            handleClient(socket)
        } catch (e: Exception) {
            Log.w(TAG, "Client handler error (dicegah): ${e.message}")
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30000
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())

            val req = parseHttpRequest(input) ?: return
            val cookieHeader = req.headers["cookie"] ?: ""
            val isAuthenticated = hasValidSession(cookieHeader)

            if (req.method == "POST" && req.path == "/login") {
                handleLogin(req, output)
                return
            }

            if (req.method == "POST" && req.path == "/logout") {
                handleLogout(output)
                return
            }

            if (!isAuthenticated) {
                if (req.path.startsWith("/api/") || req.method == "POST") {
                    sendJsonError(output, 401, "Sesi belum terautentikasi. Masukkan PIN $PIN_CODE.")
                } else {
                    sendHtmlResponse(output, 200, buildLoginPageHtml(null))
                }
                return
            }

            recordTelemetrySample()

            when {
                req.method == "GET" && (req.path == "/" || req.path == "/index.html") -> {
                    sendHtmlResponse(output, 200, buildMainPageHtml(req.query))
                }

                req.method == "GET" && req.path == "/raw" -> {
                    val file = resolveSafeStorageFile(req.query["path"] ?: "")
                    if (file == null || !file.exists() || file.isDirectory) {
                        sendTextResponse(output, 404, "File tidak ditemukan.")
                        return
                    }
                    sendFileResponse(output, file, inline = true, rangeHeader = req.headers["range"])
                }

                req.method == "GET" && req.path == "/download" -> {
                    val file = resolveSafeStorageFile(req.query["path"] ?: "")
                    if (file == null || !file.exists() || file.isDirectory) {
                        sendTextResponse(output, 404, "File tidak ditemukan.")
                        return
                    }
                    sendFileResponse(output, file, inline = false, rangeHeader = null)
                }

                req.method == "GET" && req.path == "/thumb" -> {
                    val file = resolveSafeStorageFile(req.query["path"] ?: "")
                    if (file == null || !file.exists() || file.isDirectory || !isImageFile(file)) {
                        sendTextResponse(output, 404, "Thumbnail tidak tersedia.")
                        return
                    }
                    sendThumbnailResponse(output, file)
                }

                req.method == "GET" && req.path == "/zip-batch" -> {
                    val pathsRaw = req.query["paths"] ?: ""
                    val relList = pathsRaw.split("|").map { it.trim() }.filter { it.isNotEmpty() }
                    sendZipBatchResponse(output, relList)
                }

                req.method == "POST" && req.path == "/upload" -> {
                    handleUpload(req, output)
                }

                req.method == "POST" && req.path == "/trash/move" -> {
                    val relPath = req.query["path"] ?: extractFormValue(req.body, "path") ?: ""
                    moveFileToTrash(relPath, output)
                }

                req.method == "POST" && req.path == "/trash/move-batch" -> {
                    val pathsRaw = req.query["paths"] ?: extractFormValue(req.body, "paths") ?: ""
                    moveBatchToTrash(pathsRaw, output)
                }

                req.method == "POST" && req.path == "/trash/restore" -> {
                    val name = req.query["name"] ?: extractFormValue(req.body, "name") ?: ""
                    restoreFromTrash(name, output)
                }

                req.method == "POST" && req.path == "/trash/delete" -> {
                    val name = req.query["name"] ?: extractFormValue(req.body, "name") ?: ""
                    deleteTrashItemPermanently(name, output)
                }

                req.method == "POST" && req.path == "/trash/empty" -> {
                    emptyTrashFolder(output)
                }

                req.method == "POST" && req.path == "/tools/cleanup-junk" -> {
                    val dirPath = req.query["path"] ?: extractFormValue(req.body, "path") ?: ""
                    val apply = (req.query["apply"] ?: extractFormValue(req.body, "apply")) == "1"
                    handleCleanupJunk(dirPath, apply, output)
                }

                req.method == "POST" && req.path == "/tools/bulk-rename" -> {
                    handleBulkRename(req, output)
                }

                req.method == "POST" && req.path == "/tools/convert-image" -> {
                    val relPath = req.query["path"] ?: extractFormValue(req.body, "path") ?: ""
                    val targetFmt = (req.query["fmt"] ?: extractFormValue(req.body, "fmt") ?: "jpg").lowercase(Locale.ROOT)
                    handleConvertImage(relPath, targetFmt, output)
                }

                req.method == "POST" && req.path == "/device/torch" -> {
                    val enable = (req.query["on"] ?: extractFormValue(req.body, "on")) == "1"
                    toggleFlashlight(enable, output)
                }

                req.method == "POST" && req.path == "/device/announce" -> {
                    val msg = (req.query["msg"] ?: extractFormValue(req.body, "msg") ?: "").trim()
                    showAnnouncement(msg, output)
                }

                req.method == "POST" && req.path == "/device/snap" -> {
                    val dirPath = req.query["path"] ?: extractFormValue(req.body, "path") ?: ""
                    handleRemoteCameraSnap(dirPath, output)
                }

                else -> {
                    sendTextResponse(output, 404, "Endpoint tidak ditemukan.")
                }
            }
        }
    }

    private fun hasValidSession(cookieHeader: String): Boolean {
        if (cookieHeader.isBlank()) return false
        for (part in cookieHeader.split(";")) {
            val idx = part.indexOf('=')
            if (idx > 0) {
                val k = part.substring(0, idx).trim()
                val v = part.substring(idx + 1).trim()
                if (k == SESSION_COOKIE_NAME && v == sessionToken) {
                    return true
                }
            }
        }
        return false
    }

    private fun handleLogin(req: HttpRequest, output: BufferedOutputStream) {
        val pin = (req.query["pin"] ?: extractFormValue(req.body, "pin") ?: "").trim()
        if (pin == PIN_CODE) {
            val extraHeaders = listOf(
                "Set-Cookie: $SESSION_COOKIE_NAME=$sessionToken; Path=/; HttpOnly; SameSite=Lax; Max-Age=86400",
                "Location: /"
            )
            sendRedirectResponse(output, 302, extraHeaders)
        } else {
            sendHtmlResponse(output, 401, buildLoginPageHtml("PIN salah! Coba masukkan PIN yang benar."))
        }
    }

    private fun handleLogout(output: BufferedOutputStream) {
        val extraHeaders = listOf(
            "Set-Cookie: $SESSION_COOKIE_NAME=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0",
            "Location: /"
        )
        sendRedirectResponse(output, 302, extraHeaders)
    }

    private fun computeSha256Hex(file: File): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun computeDHash64(file: File): Long? {
        return try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            val src = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            val scaled = Bitmap.createScaledBitmap(src, 9, 8, true)
            if (scaled != src) src.recycle()

            var hash = 0L
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val leftPx = scaled.getPixel(x, y)
                    val rightPx = scaled.getPixel(x + 1, y)
                    val leftLum = 0.299 * ((leftPx shr 16) and 0xFF) +
                            0.587 * ((leftPx shr 8) and 0xFF) +
                            0.114 * (leftPx and 0xFF)
                    val rightLum = 0.299 * ((rightPx shr 16) and 0xFF) +
                            0.587 * ((rightPx shr 8) and 0xFF) +
                            0.114 * (rightPx and 0xFF)
                    val bitIdx = y * 8 + x
                    if (leftLum > rightLum) {
                        hash = hash or (1L shl bitIdx)
                    }
                }
            }
            scaled.recycle()
            hash
        } catch (_: Exception) {
            null
        }
    }

    private fun hammingDistance64(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    private fun handleConvertImage(relPath: String, targetFmt: String, output: BufferedOutputStream) {
        val srcFile = resolveSafeStorageFile(relPath)
        if (srcFile == null || !srcFile.exists() || srcFile.isDirectory || !isImageFile(srcFile)) {
            sendJsonError(output, 400, "File gambar tidak valid untuk dikonversi.")
            return
        }

        val (format, ext, mime) = when (targetFmt) {
            "png" -> Triple(Bitmap.CompressFormat.PNG, "png", "image/png")
            "webp" -> {
                @Suppress("DEPRECATION")
                val wf = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    Bitmap.CompressFormat.WEBP
                }
                Triple(wf, "webp", "image/webp")
            }
            else -> Triple(Bitmap.CompressFormat.JPEG, "jpg", "image/jpeg")
        }

        val bitmap = try {
            BitmapFactory.decodeFile(srcFile.absolutePath)
        } catch (_: Exception) {
            null
        }
        if (bitmap == null) {
            sendJsonError(output, 500, "Gagal membaca bitmap gambar sumber.")
            return
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(srcFile.parentFile ?: getRootStorageDir(), "${srcFile.nameWithoutExtension}_conv_$stamp.$ext")
        try {
            FileOutputStream(outFile).use { fos ->
                bitmap.compress(format, 88, fos)
            }
            bitmap.recycle()
            notifyMediaScanner(outFile)
            sendJsonOk(output, "Berhasil konversi ($mime) ke: ${outFile.name}")
        } catch (e: Exception) {
            bitmap.recycle()
            sendJsonError(output, 500, "Gagal menyimpan hasil konversi: ${e.message}")
        }
    }

    private fun handleRemoteCameraSnap(targetDirRel: String, output: BufferedOutputStream) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            sendJsonError(output, 403, "Izin kamera (CAMERA) belum diberikan pada APK.")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            sendJsonError(output, 400, "Memerlukan Android 5.0+ untuk Camera2.")
            return
        }

        val saveDir = resolveSafeStorageFile(targetDirRel)?.takeIf { it.isDirectory }
            ?: File(getRootStorageDir(), "DCIM/RemoteSnap1901").apply { mkdirs() }

        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val backCamId = try {
            cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull()
        } catch (_: Exception) {
            null
        }

        if (backCamId == null) {
            sendJsonError(output, 404, "Kamera tidak ditemukan.")
            return
        }

        val thread = HandlerThread("RemoteSnap1901-Cam").apply { start() }
        val handler = Handler(thread.looper)
        val imageReader = ImageReader.newInstance(1280, 720, ImageFormat.JPEG, 2)
        val capturedBytesRef = AtomicReference<ByteArray?>(null)
        val photoLatch = CountDownLatch(1)
        val camOpenLatch = CountDownLatch(1)
        val camDeviceRef = AtomicReference<CameraDevice?>(null)
        val errorRef = AtomicReference<String?>(null)

        imageReader.setOnImageAvailableListener({ reader ->
            try {
                val img = reader.acquireLatestImage()
                if (img != null) {
                    img.use {
                        val buf = it.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        capturedBytesRef.set(bytes)
                        photoLatch.countDown()
                    }
                }
            } catch (e: Exception) {
                errorRef.set(e.message)
                photoLatch.countDown()
            }
        }, handler)

        try {
            cm.openCamera(backCamId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    camDeviceRef.set(camera)
                    camOpenLatch.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    errorRef.set("Kamera terputus (mungkin dipakai aplikasi lain).")
                    try { camera.close() } catch (_: Exception) {}
                    camOpenLatch.countDown()
                    photoLatch.countDown()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    errorRef.set("Error kamera kode: $error")
                    try { camera.close() } catch (_: Exception) {}
                    camOpenLatch.countDown()
                    photoLatch.countDown()
                }
            }, handler)

            if (!camOpenLatch.await(5, TimeUnit.SECONDS)) {
                sendJsonError(output, 504, "Timeout membuka kamera.")
                return
            }

            val cam = camDeviceRef.get()
            if (cam == null) {
                sendJsonError(output, 500, errorRef.get() ?: "Kamera gagal dibuka.")
                return
            }

            val sessionLatch = CountDownLatch(1)
            val sessionRef = AtomicReference<CameraCaptureSession?>(null)

            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(imageReader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    sessionRef.set(session)
                    sessionLatch.countDown()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    errorRef.set("Gagal mengonfigurasi sesi kamera.")
                    sessionLatch.countDown()
                    photoLatch.countDown()
                }
            }, handler)

            if (!sessionLatch.await(4, TimeUnit.SECONDS)) {
                sendJsonError(output, 504, "Timeout sesi kamera.")
                return
            }

            val session = sessionRef.get()
            if (session != null) {
                val reqBuilder = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(imageReader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                }
                session.capture(reqBuilder.build(), null, handler)
                photoLatch.await(6, TimeUnit.SECONDS)
            }

            val bytes = capturedBytesRef.get()
            if (bytes == null || bytes.isEmpty()) {
                sendJsonError(output, 500, errorRef.get() ?: "Foto tidak tertangkap.")
                return
            }

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(saveDir, "SNAP_${stamp}.jpg")
            FileOutputStream(outFile).use { it.write(bytes) }
            notifyMediaScanner(outFile)
            sendJsonOk(output, "Foto jarak jauh tersimpan: /${toRelativePath(outFile)}")
        } catch (e: Exception) {
            sendJsonError(output, 500, "Gagal ambil foto: ${e.message}")
        } finally {
            try { camDeviceRef.get()?.close() } catch (_: Exception) {}
            try { imageReader.close() } catch (_: Exception) {}
            try { thread.quitSafely() } catch (_: Exception) {}
        }
    }

    private fun handleUpload(req: HttpRequest, output: BufferedOutputStream) {
        val targetRel = req.query["path"] ?: ""
        val autoTimestamp = req.query["timestamp"] == "1"
        val destDir = resolveSafeStorageFile(targetRel)
        if (destDir == null || !destDir.isDirectory) {
            sendJsonError(output, 400, "Folder tujuan upload tidak valid.")
            return
        }

        val contentType = req.headers["content-type"] ?: ""
        val boundaryMatch = Regex("boundary=([^;]+)").find(contentType)
        if (boundaryMatch == null) {
            sendJsonError(output, 400, "Format upload harus multipart/form-data.")
            return
        }

        val boundary = "--" + boundaryMatch.groupValues[1].trim().trim('"')
        val boundaryBytes = boundary.toByteArray(StandardCharsets.ISO_8859_1)
        val savedNames = mutableListOf<String>()

        var pos = indexOfBytes(req.body, boundaryBytes, 0)
        while (pos >= 0) {
            val partStart = pos + boundaryBytes.size
            if (partStart + 1 < req.body.size &&
                req.body[partStart].toInt() == '-'.code &&
                req.body[partStart + 1].toInt() == '-'.code
            ) {
                break
            }
            val headerEnd = indexOfBytes(req.body, "\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1), partStart)
            if (headerEnd < 0) break

            val partHeadersStr = String(req.body, partStart, headerEnd - partStart, StandardCharsets.ISO_8859_1)
            val dataStart = headerEnd + 4
            val nextBoundary = indexOfBytes(req.body, boundaryBytes, dataStart)
            if (nextBoundary < 0) break

            var dataEnd = nextBoundary
            if (dataEnd >= 2 &&
                req.body[dataEnd - 2].toInt() == '\r'.code &&
                req.body[dataEnd - 1].toInt() == '\n'.code
            ) {
                dataEnd -= 2
            }

            val filenameMatch = Regex("filename=\"([^\"]+)\"").find(partHeadersStr)
            if (filenameMatch != null && dataEnd >= dataStart) {
                val rawName = File(filenameMatch.groupValues[1].replace('\\', '/')).name
                if (rawName.isNotBlank()) {
                    val finalName = if (autoTimestamp) {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        val ext = rawName.substringAfterLast('.', "")
                        val base = rawName.substringBeforeLast('.', rawName).replace(Regex("[^a-zA-Z0-9_-]"), "_")
                        if (ext.isNotBlank()) "${stamp}_${base}.${ext.lowercase(Locale.ROOT)}" else "${stamp}_${base}"
                    } else {
                        rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    }

                    var outFile = File(destDir, finalName)
                    if (outFile.exists()) {
                        val uniq = SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date())
                        val ext = outFile.extension
                        val base = outFile.nameWithoutExtension
                        outFile = File(destDir, if (ext.isNotBlank()) "${base}_${uniq}.$ext" else "${base}_${uniq}")
                    }

                    FileOutputStream(outFile).use { fos ->
                        fos.write(req.body, dataStart, dataEnd - dataStart)
                    }
                    notifyMediaScanner(outFile)
                    savedNames.add(outFile.name)
                }
            }

            pos = nextBoundary
        }

        if (savedNames.isEmpty()) {
            sendJsonError(output, 400, "Tidak ada file valid yang diterima.")
        } else {
            sendJsonOk(output, "Berhasil mengunggah ${savedNames.size} file: ${savedNames.joinToString(", ")}")
        }
    }

    private fun sendZipBatchResponse(output: BufferedOutputStream, relPaths: List<String>) {
        val validFiles = relPaths.mapNotNull { rel ->
            val f = resolveSafeStorageFile(rel)
            if (f != null && f.exists()) f else null
        }
        if (validFiles.isEmpty()) {
            sendTextResponse(output, 404, "Tidak ada file/folder valid untuk di-ZIP.")
            return
        }

        val zipName = "batch_1901_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.zip"
        val headers = listOf(
            "Content-Type: application/zip",
            "Content-Disposition: attachment; filename=\"$zipName\""
        )
        writeHttpHead(output, 200, headers)

        ZipOutputStream(output).use { zos ->
            for (item in validFiles) {
                addFileOrFolderToZip(zos, item, item.name)
            }
            zos.finish()
        }
        output.flush()
    }

    private fun addFileOrFolderToZip(zos: ZipOutputStream, file: File, entryName: String) {
        if (file.isDirectory) {
            val cleanDir = if (entryName.endsWith("/")) entryName else "$entryName/"
            zos.putNextEntry(ZipEntry(cleanDir))
            zos.closeEntry()
            for (child in file.listFiles() ?: emptyArray()) {
                addFileOrFolderToZip(zos, child, "$cleanDir${child.name}")
            }
        } else {
            zos.putNextEntry(ZipEntry(entryName))
            FileInputStream(file).use { fis ->
                fis.copyTo(zos, bufferSize = 32 * 1024)
            }
            zos.closeEntry()
        }
    }

    // Hapus massal sesuai centang -> pindah ke /trashbyramdanganteng
    private fun moveBatchToTrash(pathsRaw: String, output: BufferedOutputStream) {
        val items = pathsRaw.split("|").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (items.isEmpty()) {
            sendJsonError(output, 400, "Centang minimal 1 file/folder dulu.")
            return
        }

        val trashDir = ensureTrashFolderExists().canonicalFile
        val rootCanon = getRootStorageDir().canonicalFile
        var movedCount = 0
        val failedList = mutableListOf<String>()

        for (relPath in items) {
            val target = resolveSafeStorageFile(relPath)
            if (target == null || !target.exists()) {
                failedList.add(relPath)
                continue
            }
            val targetCanon = target.canonicalFile
            if (targetCanon == rootCanon || targetCanon == trashDir || targetCanon.path.startsWith("${trashDir.path}${File.separator}")) {
                failedList.add(relPath)
                continue
            }

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val safeBaseName = targetCanon.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val trashedFileName = "${timestamp}__${safeBaseName}"
            val trashedDest = File(trashDir, trashedFileName)
            val metaFile = File(trashDir, "$trashedFileName.meta")

            if (moveRecursive(targetCanon, trashedDest)) {
                val originalRel = toRelativePath(targetCanon)
                metaFile.writeText(
                    "original_rel=$originalRel\ndeleted_at=$timestamp\nis_dir=${targetCanon.isDirectory}\n",
                    StandardCharsets.UTF_8
                )
                notifyMediaScanner(trashedDest)
                movedCount++
            } else {
                failedList.add(relPath)
            }
        }

        if (movedCount == 0 && failedList.isNotEmpty()) {
            sendJsonError(output, 400, "Gagal memindahkan item terpilih ke /$TRASH_FOLDER_NAME.")
            return
        }

        val extra = if (failedList.isNotEmpty()) " (Gagal: ${failedList.joinToString(", ")})" else ""
        sendJsonOk(output, "Dipindahkan ke /$TRASH_FOLDER_NAME: $movedCount item$extra")
    }

    private fun moveFileToTrash(relPath: String, output: BufferedOutputStream) {
        val target = resolveSafeStorageFile(relPath)
        val trashDir = ensureTrashFolderExists().canonicalFile

        if (target == null || !target.exists()) {
            sendJsonError(output, 404, "Item tidak ditemukan.")
            return
        }

        val targetCanon = target.canonicalFile
        val rootCanon = getRootStorageDir().canonicalFile
        if (targetCanon == rootCanon || targetCanon == trashDir || targetCanon.path.startsWith("${trashDir.path}${File.separator}")) {
            sendJsonError(output, 400, "Folder akar atau isi /$TRASH_FOLDER_NAME tidak bisa dipindahkan ke sampah.")
            return
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val safeBaseName = targetCanon.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val trashedFileName = "${timestamp}__${safeBaseName}"
        val trashedDest = File(trashDir, trashedFileName)
        val metaFile = File(trashDir, "$trashedFileName.meta")

        if (!moveRecursive(targetCanon, trashedDest)) {
            sendJsonError(output, 500, "Gagal memindahkan ke /$TRASH_FOLDER_NAME.")
            return
        }

        val originalRel = toRelativePath(targetCanon)
        metaFile.writeText(
            "original_rel=$originalRel\ndeleted_at=$timestamp\nis_dir=${targetCanon.isDirectory}\n",
            StandardCharsets.UTF_8
        )
        notifyMediaScanner(trashedDest)
        sendJsonOk(output, "Dipindahkan ke /$TRASH_FOLDER_NAME: ${targetCanon.name}")
    }

    private fun restoreFromTrash(trashItemName: String, output: BufferedOutputStream) {
        val trashDir = ensureTrashFolderExists().canonicalFile
        val cleanName = File(trashItemName).name
        if (cleanName.isBlank() || cleanName.endsWith(".meta")) {
            sendJsonError(output, 400, "Nama item sampah tidak valid.")
            return
        }

        val trashedItem = File(trashDir, cleanName).canonicalFile
        if (!trashedItem.exists() || !trashedItem.path.startsWith("${trashDir.path}${File.separator}")) {
            sendJsonError(output, 404, "Item tidak ditemukan di /$TRASH_FOLDER_NAME.")
            return
        }

        val metaFile = File(trashDir, "$cleanName.meta")
        var originalRel = ""
        if (metaFile.exists()) {
            for (line in metaFile.readLines(StandardCharsets.UTF_8)) {
                if (line.startsWith("original_rel=")) {
                    originalRel = line.removePrefix("original_rel=").trim()
                }
            }
        }

        val fallbackName = cleanName.substringAfter("__", cleanName)
        val destinationRel = if (originalRel.isNotBlank()) originalRel else fallbackName
        var destFile = resolveSafeStorageFile(destinationRel) ?: File(getRootStorageDir(), fallbackName)

        destFile.parentFile?.mkdirs()
        if (destFile.exists()) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val base = destFile.nameWithoutExtension
            val ext = destFile.extension
            val renamed = if (ext.isNotBlank()) "${base}_restored_${stamp}.$ext" else "${base}_restored_${stamp}"
            destFile = File(destFile.parentFile ?: getRootStorageDir(), renamed)
        }

        if (!moveRecursive(trashedItem, destFile)) {
            sendJsonError(output, 500, "Gagal mengembalikan file dari sampah.")
            return
        }

        if (metaFile.exists()) metaFile.delete()
        notifyMediaScanner(destFile)
        sendJsonOk(output, "Dikembalikan ke: /${toRelativePath(destFile)}")
    }

    private fun deleteTrashItemPermanently(trashItemName: String, output: BufferedOutputStream) {
        val trashDir = ensureTrashFolderExists().canonicalFile
        val cleanName = File(trashItemName).name
        if (cleanName.isBlank() || cleanName.endsWith(".meta")) {
            sendJsonError(output, 400, "Nama item sampah tidak valid.")
            return
        }

        val trashedItem = File(trashDir, cleanName).canonicalFile
        if (!trashedItem.exists() || !trashedItem.path.startsWith("${trashDir.path}${File.separator}")) {
            sendJsonError(output, 404, "Item sampah tidak ditemukan.")
            return
        }

        val deleted = deleteRecursive(trashedItem)
        val metaFile = File(trashDir, "$cleanName.meta")
        if (metaFile.exists()) metaFile.delete()

        if (!deleted) {
            sendJsonError(output, 500, "Gagal menghapus permanen item sampah.")
            return
        }
        sendJsonOk(output, "Dihapus permanen dari /$TRASH_FOLDER_NAME.")
    }

    private fun emptyTrashFolder(output: BufferedOutputStream) {
        val trashDir = ensureTrashFolderExists().canonicalFile
        val children = trashDir.listFiles() ?: emptyArray()
        var allOk = true
        for (child in children) {
            if (!deleteRecursive(child)) allOk = false
        }
        if (allOk) {
            sendJsonOk(output, "Folder /$TRASH_FOLDER_NAME berhasil dikosongkan.")
        } else {
            sendJsonError(output, 500, "Sebagian isi /$TRASH_FOLDER_NAME gagal dihapus.")
        }
    }

    private fun handleCleanupJunk(dirPath: String, apply: Boolean, output: BufferedOutputStream) {
        val targetDir = resolveSafeStorageFile(dirPath)
        if (targetDir == null || !targetDir.isDirectory) {
            sendJsonError(output, 400, "Direktori tidak valid.")
            return
        }
        val trashCanon = ensureTrashFolderExists().canonicalFile
        val candidates = mutableListOf<File>()

        fun scan(f: File) {
            if (f.canonicalFile == trashCanon) return
            val children = f.listFiles() ?: return
            for (c in children) {
                if (c.canonicalFile == trashCanon) continue
                if (c.isDirectory) {
                    scan(c)
                    val after = c.listFiles()
                    if (after != null && after.isEmpty()) {
                        candidates.add(c)
                    }
                } else {
                    val lower = c.name.lowercase(Locale.ROOT)
                    if (c.length() == 0L || lower.endsWith(".tmp") || lower.endsWith(".temp")) {
                        candidates.add(c)
                    }
                }
            }
        }
        scan(targetDir)

        if (!apply) {
            val previewList = candidates.take(25).joinToString(" | ") { toRelativePath(it) }
            sendJsonOk(output, "Pratinjau (${candidates.size} item): $previewList")
            return
        }

        var removed = 0
        for (item in candidates.sortedByDescending { it.absolutePath.length }) {
            if (item.exists() && item.delete()) {
                removed++
            }
        }
        sendJsonOk(output, "Berhasil membersihkan $removed item kosong/sementara.")
    }

    private fun handleBulkRename(req: HttpRequest, output: BufferedOutputStream) {
        val dirPath = req.query["path"] ?: extractFormValue(req.body, "path") ?: ""
        val prefix = req.query["prefix"] ?: extractFormValue(req.body, "prefix") ?: ""
        val suffix = req.query["suffix"] ?: extractFormValue(req.body, "suffix") ?: ""
        val findStr = req.query["find"] ?: extractFormValue(req.body, "find") ?: ""
        val replaceStr = req.query["replace"] ?: extractFormValue(req.body, "replace") ?: ""
        val apply = (req.query["apply"] ?: extractFormValue(req.body, "apply")) == "1"

        val dir = resolveSafeStorageFile(dirPath)
        if (dir == null || !dir.isDirectory) {
            sendJsonError(output, 400, "Folder tidak valid.")
            return
        }

        val items = (dir.listFiles() ?: emptyArray()).filter { !it.isDirectory }
        val previews = mutableListOf<String>()
        var renamedCount = 0

        for (f in items) {
            val ext = f.extension
            val base = f.nameWithoutExtension
            val replaced = if (findStr.isNotEmpty()) base.replace(findStr, replaceStr) else base
            val newBase = "$prefix$replaced$suffix"
            val newName = if (ext.isNotBlank()) "$newBase.$ext" else newBase
            if (newName != f.name && newName.isNotBlank()) {
                previews.add("${f.name} → $newName")
                if (apply) {
                    val dest = File(dir, newName)
                    if (!dest.exists() && f.renameTo(dest)) {
                        renamedCount++
                        notifyMediaScanner(dest)
                    }
                }
            }
        }

        if (!apply) {
            sendJsonOk(output, "Pratinjau (${previews.size} file): ${previews.take(15).joinToString(" ; ")}")
        } else {
            sendJsonOk(output, "Berhasil me-rename $renamedCount file.")
        }
    }

    private fun toggleFlashlight(enable: Boolean, output: BufferedOutputStream) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val cameraId = cm.cameraIdList.firstOrNull()
                if (cameraId != null) {
                    cm.setTorchMode(cameraId, enable)
                    sendJsonOk(output, if (enable) "Senter HP #2 dinyalakan." else "Senter HP #2 dimatikan.")
                    return
                }
            }
            sendJsonError(output, 400, "Perangkat tidak mendukung kontrol senter.")
        } catch (e: Exception) {
            sendJsonError(output, 500, "Gagal mengubah senter: ${e.message}")
        }
    }

    private fun showAnnouncement(msg: String, output: BufferedOutputStream) {
        if (msg.isBlank()) {
            sendJsonError(output, 400, "Pesan pengumuman kosong.")
            return
        }
        lastAnnouncement = msg
        lastAnnouncementAt = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                    .setContentTitle("Pengumuman :1901 ($lastAnnouncementAt)")
                    .setContentText(msg)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .build()
                nm.notify(NOTIFICATION_ID + 7, notif)
            } catch (_: Exception) {
            }
        }
        sendJsonOk(output, "Pengumuman terkirim ke layar HP #2: \"$msg\"")
    }

    private fun getBatteryAndTemp(): Pair<Int, Float> {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
            val tempC = if (tempTenths >= 0) tempTenths / 10.0f else -1.0f
            Pair(pct, tempC)
        } catch (_: Exception) {
            Pair(-1, -1.0f)
        }
    }

    private fun recordTelemetrySample() {
        val (pct, tempC) = getBatteryAndTemp()
        val label = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        telemetryHistory.add(TelemetrySample(label, pct, tempC))
        while (telemetryHistory.size > 30) {
            telemetryHistory.poll()
        }
    }

    private fun isThermalThrottlingActive(): Boolean {
        val (_, tempC) = getBatteryAndTemp()
        return tempC >= 41.0f
    }

    private fun getSystemHealthSummary(): String {
        val (pct, tempC) = getBatteryAndTemp()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val availRam = formatSize(memInfo.availMem)
        val totalRam = formatSize(memInfo.totalMem)

        val stat = StatFs(getRootStorageDir().absolutePath)
        val freeStorage = formatSize(stat.availableBytes)
        val totalStorage = formatSize(stat.totalBytes)

        val tempText = if (tempC >= 0f) String.format(Locale.US, "%.1f°C", tempC) else "N/A"
        val pctText = if (pct >= 0) "$pct%" else "N/A"
        val throttleText = if (isThermalThrottlingActive()) "AKTIF (Throttle ON)" else "Normal"

        return "Baterai: $pctText • Suhu: $tempText • Status: $throttleText • RAM Bebas: $availRam / $totalRam • Penyimpanan Bebas: $freeStorage / $totalStorage"
    }

    private fun buildLoginPageHtml(errorMessage: String?): String {
        val errHtml = if (errorMessage != null) {
            """<div class="err">${escapeHtml(errorMessage)}</div>"""
        } else {
            ""
        }
        return """
<!DOCTYPE html>
<html lang="id">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Kunci PIN :1901</title>
<style>
  body { font-family: Arial, sans-serif; background: #101318; color: #f1f5f9; display: flex; justify-content: center; align-items: center; min-height: 100vh; margin: 0; padding: 16px; }
  .card { background: #1a202c; border: 1px solid #2d3748; border-radius: 12px; padding: 28px 24px; width: 100%; max-width: 360px; }
  h2 { margin: 0 0 8px; font-size: 20px; }
  p { margin: 0 0 18px; color: #94a3b8; font-size: 14px; }
  input[type=password] { width: 100%; box-sizing: border-box; padding: 12px 14px; font-size: 18px; letter-spacing: 6px; text-align: center; border-radius: 8px; border: 1px solid #475569; background: #0f172a; color: #fff; margin-bottom: 14px; }
  button { width: 100%; padding: 12px; font-size: 15px; font-weight: bold; border: none; border-radius: 8px; background: #2563eb; color: #fff; cursor: pointer; }
  .err { background: #451a1a; border: 1px solid #dc2626; color: #fecaca; padding: 10px 12px; border-radius: 8px; margin-bottom: 14px; font-size: 13px; }
</style>
</head>
<body>
  <div class="card">
    <h2>Akses Server :1901</h2>
    <p>Masukkan PIN keamanan untuk membuka File Manager &amp; Galeri.</p>
    $errHtml
    <form method="POST" action="/login">
      <input type="password" name="pin" inputmode="numeric" maxlength="10" placeholder="••••" autofocus required>
      <button type="submit">Masuk</button>
    </form>
  </div>
</body>
</html>
        """.trimIndent()
    }

    private fun buildMainPageHtml(query: Map<String, String>): String {
        val relPath = query["path"] ?: ""
        val viewMode = query["view"] ?: "browser"
        val kioskMode = query["kiosk"] == "1"
        val sortMode = query["sort"] ?: "name"
        val orientFilter = query["orient"] ?: "all"
        val sessionGroup = query["session"] == "1"
        val inspectRel = query["inspect"] ?: ""
        val scanMode = query["scan"] ?: ""

        val trashDir = ensureTrashFolderExists()

        if (inspectRel.isNotEmpty()) {
            val target = resolveSafeStorageFile(inspectRel)
            if (target != null && target.exists() && !target.isDirectory) {
                val contentBody = if (target.extension.lowercase(Locale.ROOT) == "zip") {
                    val entries = mutableListOf<String>()
                    try {
                        ZipInputStream(BufferedInputStream(FileInputStream(target))).use { zis ->
                            var ze = zis.nextEntry
                            var count = 0
                            while (ze != null && count < 200) {
                                entries.add("${if (ze.isDirectory) "[DIR]" else "[FILE]"} ${ze.name} (${ze.size} B)")
                                zis.closeEntry()
                                ze = zis.nextEntry
                                count++
                            }
                        }
                    } catch (e: Exception) {
                        entries.add("Gagal membaca ZIP: ${e.message}")
                    }
                    escapeHtml(entries.joinToString("\n"))
                } else {
                    escapeHtml(target.readText(StandardCharsets.UTF_8).take(60000))
                }

                return """
<!DOCTYPE html>
<html lang="id">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Inspector — ${escapeHtml(target.name)}</title>
<style>
  body { font-family: monospace; background: #0f172a; color: #e2e8f0; margin: 0; padding: 16px; }
  pre { background: #1e293b; padding: 14px; border-radius: 10px; overflow: auto; white-space: pre-wrap; word-break: break-all; }
  a.btn { display: inline-block; margin-bottom: 12px; padding: 8px 12px; background: #2563eb; color: #fff; text-decoration: none; border-radius: 8px; font-family: Arial, sans-serif; }
</style>
</head>
<body>
  <a class="btn" href="javascript:history.back()">← Kembali</a>
  <h3>${escapeHtml(target.name)} (${formatSize(target.length())})</h3>
  <pre>$contentBody</pre>
</body>
</html>
                """.trimIndent()
            }
        }

        if (viewMode == "trash") {
            val rawChildren = (trashDir.listFiles() ?: emptyArray())
                .filter { !it.name.endsWith(".meta") }
                .sortedByDescending { it.lastModified() }

            val rowsHtml = if (rawChildren.isEmpty()) {
                """<div class="empty">Folder sampah <b>/$TRASH_FOLDER_NAME</b> masih kosong.</div>"""
            } else {
                rawChildren.joinToString("\n") { item ->
                    val meta = File(trashDir, "${item.name}.meta")
                    var origPath = "(tidak tercatat)"
                    if (meta.exists()) {
                        for (line in meta.readLines(StandardCharsets.UTF_8)) {
                            if (line.startsWith("original_rel=")) {
                                val r = line.removePrefix("original_rel=").trim()
                                origPath = if (r.isBlank()) "/" else "/$r"
                            }
                        }
                    }
                    val displayName = escapeHtml(item.name.substringAfter("__", item.name))
                    val encodedName = urlEncode(item.name)
                    val sizeText = if (item.isDirectory) "Folder" else formatSize(item.length())
                    """
<div class="item">
  <div>
    <div class="name">$displayName</div>
    <div class="sub">Asal: ${escapeHtml(origPath)} • $sizeText</div>
  </div>
  <div class="actions">
    <button class="btn-ok" onclick="postAction('/trash/restore?name=$encodedName')">Restore</button>
    <button class="btn-del" onclick="postAction('/trash/delete?name=$encodedName', 'Hapus permanen item ini?')">Hapus Permanen</button>
  </div>
</div>
                    """.trimIndent()
                }
            }

            return """
<!DOCTYPE html>
<html lang="id">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Sampah /$TRASH_FOLDER_NAME — :1901</title>
<style>
  body { font-family: Arial, sans-serif; background: #0f172a; color: #e2e8f0; margin: 0; padding: 16px; }
  .top { display: flex; flex-wrap: wrap; gap: 10px; justify-content: space-between; margin-bottom: 16px; }
  a, button { padding: 8px 12px; border-radius: 8px; border: 1px solid #334155; background: #1e293b; color: #f8fafc; text-decoration: none; font-size: 13px; cursor: pointer; }
  .btn-ok { background: #15803d; border-color: #16a34a; }
  .btn-del { background: #991b1b; border-color: #dc2626; }
  .item { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 10px; background: #1e293b; border: 1px solid #334155; border-radius: 10px; padding: 12px; margin-bottom: 10px; }
  .name { font-weight: bold; font-size: 14px; word-break: break-all; }
  .sub { font-size: 12px; color: #94a3b8; margin-top: 3px; }
  .actions { display: flex; gap: 8px; }
  .empty { background: #1e293b; border: 1px dashed #475569; padding: 24px; border-radius: 10px; text-align: center; color: #94a3b8; }
</style>
</head>
<body>
  <div class="top">
    <div>
      <h2 style="margin:0;">Sampah: /$TRASH_FOLDER_NAME</h2>
      <div style="font-size:12px;color:#94a3b8;">File yang dihapus masuk ke sini sebelum dihapus permanen</div>
    </div>
    <div style="display:flex;gap:8px;flex-wrap:wrap;">
      <a href="/">← File Manager</a>
      <button class="btn-del" onclick="postAction('/trash/empty', 'Kosongkan seluruh /$TRASH_FOLDER_NAME secara permanen?')">Kosongkan Sampah</button>
    </div>
  </div>
  $rowsHtml
<script>
async function postAction(url, confirmMsg) {
  if (confirmMsg && !confirm(confirmMsg)) return;
  const res = await fetch(url, { method: 'POST' });
  const data = await res.json().catch(() => ({}));
  alert(data.message || (res.ok ? 'Berhasil' : 'Gagal'));
  if (res.ok) location.reload();
}
</script>
</body>
</html>
            """.trimIndent()
        }

        val currentDir = resolveSafeStorageFile(relPath) ?: getRootStorageDir()
        val targetDir = if (currentDir.isDirectory) currentDir else getRootStorageDir()
        val currentRel = toRelativePath(targetDir)
        val parentRel = if (currentRel.isEmpty()) "" else currentRel.substringBeforeLast("/", "")
        val trashCanon = trashDir.canonicalFile

        var scanPanelHtml = ""
        if (scanMode == "sha256" || scanMode == "dhash") {
            val allImgs = mutableListOf<File>()
            fun collectImgs(dir: File) {
                if (dir.canonicalFile == trashCanon || allImgs.size >= 200) return
                for (c in dir.listFiles() ?: emptyArray()) {
                    if (allImgs.size >= 200) break
                    if (c.isDirectory) collectImgs(c)
                    else if (isImageFile(c)) allImgs.add(c)
                }
            }
            collectImgs(targetDir)

            if (scanMode == "sha256") {
                val byHash = LinkedHashMap<String, MutableList<File>>()
                for (f in allImgs) {
                    val h = computeSha256Hex(f) ?: continue
                    byHash.getOrPut(h) { mutableListOf() }.add(f)
                }
                val dupGroups = byHash.values.filter { it.size > 1 }
                val body = if (dupGroups.isEmpty()) {
                    "Tidak ada duplikat persis SHA-256 pada ${allImgs.size} foto yang dipindai."
                } else {
                    dupGroups.joinToString("<br><br>") { grp ->
                        "<b>Kelompok Duplikat (${grp.size} file):</b><br>" + grp.joinToString("<br>") {
                            val r = urlEncode(toRelativePath(it))
                            """${escapeHtml(toRelativePath(it))} (${formatSize(it.length())}) <button class="mini del" onclick="moveToTrash('$r','${escapeHtml(it.name)}')">Hapus</button>"""
                        }
                    }
                }
                scanPanelHtml = """<div class="panel"><b>Hasil Pindai Duplikat SHA-256 (#1):</b><br><br>$body</div>"""
            } else {
                val hashes = allImgs.mapNotNull { f -> computeDHash64(f)?.let { h -> Pair(f, h) } }
                val pairs = mutableListOf<String>()
                for (i in hashes.indices) {
                    for (j in i + 1 until hashes.size) {
                        val dist = hammingDistance64(hashes[i].second, hashes[j].second)
                        if (dist <= 8 && pairs.size < 30) {
                            pairs.add("Mirip (jarak $dist): <b>${escapeHtml(toRelativePath(hashes[i].first))}</b> ↔ <b>${escapeHtml(toRelativePath(hashes[j].first))}</b>")
                        }
                    }
                }
                val body = if (pairs.isEmpty()) {
                    "Tidak ada pasangan foto mirip visual (dHash ≤ 8) pada ${hashes.size} foto."
                } else {
                    pairs.joinToString("<br>")
                }
                scanPanelHtml = """<div class="panel"><b>Hasil Pindai Mirip Visual dHash (#2):</b><br><br>$body</div>"""
            }
        }

        var entries = (targetDir.listFiles() ?: emptyArray())
            .filter { it.canonicalFile != trashCanon }
            .toList()

        if (orientFilter != "all" && !kioskMode) {
            entries = entries.filter { f ->
                if (f.isDirectory) return@filter true
                if (!isImageFile(f)) return@filter false
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, opts)
                val w = opts.outWidth
                val h = opts.outHeight
                if (w <= 0 || h <= 0) return@filter false
                when (orientFilter) {
                    "portrait" -> h > w
                    "landscape" -> w > h
                    "square" -> w == h
                    else -> true
                }
            }
        }

        entries = when (sortMode) {
            "largest" -> entries.sortedWith(compareBy<File> { it.isDirectory }.thenByDescending { it.length() })
            "oldest" -> entries.sortedWith(compareBy<File> { it.isDirectory }.thenBy { it.lastModified() })
            "newest" -> entries.sortedWith(compareBy<File> { it.isDirectory }.thenByDescending { it.lastModified() })
            else -> entries.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
        }

        val cardsHtml = if (entries.isEmpty()) {
            """<div class="empty">Folder ini kosong atau tidak ada item yang cocok.</div>"""
        } else if (viewMode == "timeline" && !kioskMode) {
            val photoEntries = entries.filter { !it.isDirectory && isImageFile(it) }
                .sortedByDescending { it.lastModified() }
            if (photoEntries.isEmpty()) {
                """<div class="empty">Tidak ada foto di folder ini untuk timeline.</div>"""
            } else {
                val sb = StringBuilder()
                val yearFmt = SimpleDateFormat("yyyy", Locale.US)
                val monthFmt = SimpleDateFormat("yyyy-MM", Locale.US)
                val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                var curYear = ""
                var curMonth = ""
                var curDay = ""

                for (file in photoEntries) {
                    val d = Date(file.lastModified())
                    val y = yearFmt.format(d)
                    val m = monthFmt.format(d)
                    val day = dayFmt.format(d)
                    if (y != curYear) {
                        curYear = y
                        sb.append("""<div class="session-banner">🗓️ Tahun $y</div>""")
                    }
                    if (m != curMonth) {
                        curMonth = m
                        sb.append("""<div class="session-banner" style="margin-left:8px;">📆 Bulan $m</div>""")
                    }
                    if (day != curDay) {
                        curDay = day
                        sb.append("""<div class="session-banner" style="margin-left:16px;">📌 Hari $day</div>""")
                    }
                    val itemRel = toRelativePath(file)
                    val encRel = urlEncode(itemRel)
                    val safeName = escapeHtml(file.name)
                    sb.append(
                        """
<div class="card">
  <div class="preview"><img class="thumb" src="/thumb?path=$encRel" loading="lazy" alt="$safeName"></div>
  <div class="info">
    <a class="title" href="/raw?path=$encRel" target="_blank">$safeName</a>
    <div class="meta">${formatSize(file.length())} • $day</div>
  </div>
  <div class="btns">
    <input type="checkbox" class="batch-chk" value="$itemRel" title="Pilih item">
    <a class="mini" href="/download?path=$encRel">Unduh</a>
    <button class="mini del" onclick="moveToTrash('$encRel', '$safeName')">Hapus</button>
  </div>
</div>
                        """.trimIndent()
                    )
                }
                sb.toString()
            }
        } else {
            val sb = StringBuilder()
            var lastSessionKey: String? = null
            val sessionFmt = SimpleDateFormat("yyyy-MM-dd HH", Locale.US)

            for (file in entries) {
                if (sessionGroup && !file.isDirectory) {
                    val key = sessionFmt.format(Date(file.lastModified()))
                    if (key != lastSessionKey) {
                        lastSessionKey = key
                        sb.append("""<div class="session-banner">📅 Sesi Waktu: $key:00</div>""")
                    }
                }

                val itemRel = toRelativePath(file)
                val encRel = urlEncode(itemRel)
                val safeName = escapeHtml(file.name)
                val isImg = !file.isDirectory && isImageFile(file)
                val isVid = !file.isDirectory && isVideoFile(file)
                val isAud = !file.isDirectory && isAudioFile(file)
                val ext = file.extension.lowercase(Locale.ROOT)
                val isInspectable = !file.isDirectory && (ext in setOf("txt", "log", "csv", "json", "xml", "md", "zip"))

                val thumbHtml = when {
                    isImg -> """<img class="thumb" src="/thumb?path=$encRel" loading="lazy" alt="$safeName">"""
                    isVid -> """<video class="thumb" src="/raw?path=$encRel" controls preload="metadata"></video>"""
                    isAud -> """<audio style="width:100%;" src="/raw?path=$encRel" controls preload="none"></audio>"""
                    file.isDirectory -> """<div class="icon">📁</div>"""
                    else -> """<div class="icon">📄</div>"""
                }

                val openLink = if (file.isDirectory) {
                    """<a class="title" href="/?path=$encRel&sort=$sortMode&orient=$orientFilter">$safeName</a>"""
                } else {
                    """<a class="title" href="/raw?path=$encRel" target="_blank">$safeName</a>"""
                }

                val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(file.lastModified()))
                val metaText = if (file.isDirectory) "Folder • $dateStr" else "${formatSize(file.length())} • $dateStr"

                val actionButtons = if (kioskMode) {
                    ""
                } else {
                    val inspectBtn = if (isInspectable) {
                        """<a class="mini" href="/?inspect=$encRel">Lihat</a>"""
                    } else ""
                    val convBtn = if (isImg) {
                        """<button class="mini" onclick="convertImg('$encRel', 'jpg')">JPG</button><button class="mini" onclick="convertImg('$encRel', 'webp')">WEBP</button>"""
                    } else ""
                    val dlBtn = if (!file.isDirectory) {
                        """<a class="mini" href="/download?path=$encRel">Unduh</a>"""
                    } else ""
                    """
<div class="btns">
  <input type="checkbox" class="batch-chk" value="$itemRel" title="Pilih item">
  $inspectBtn
  $convBtn
  $dlBtn
  <button class="mini del" onclick="moveToTrash('$encRel', '$safeName')">Hapus</button>
</div>
                    """.trimIndent()
                }

                sb.append(
                    """
<div class="card">
  <div class="preview">$thumbHtml</div>
  <div class="info">
    $openLink
    <div class="meta">$metaText</div>
  </div>
  $actionButtons
</div>
                    """.trimIndent()
                )
            }
            sb.toString()
        }

        val upButton = if (currentRel.isNotEmpty() && !kioskMode) {
            """<a class="nav-btn" href="/?path=${urlEncode(parentRel)}">↑ Naik</a>"""
        } else ""

        val kioskToggle = if (kioskMode) {
            """<a class="nav-btn" href="/?path=${urlEncode(currentRel)}">Keluar Kiosk</a>"""
        } else {
            """<a class="nav-btn" href="/?path=${urlEncode(currentRel)}&kiosk=1">🖼️ Mode Kiosk (#99)</a>"""
        }

        val historyRows = telemetryHistory.toList().takeLast(8).joinToString(" | ") { sample ->
            "${sample.timeLabel}: ${sample.batteryPct}% / ${String.format(Locale.US, "%.1f", sample.tempC)}°C"
        }

        return """
<!DOCTYPE html>
<html lang="id">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>File &amp; Gallery :1901</title>
<style>
  :root { --bg:#0f172a; --card:#1e293b; --text:#e2e8f0; --muted:#94a3b8; --border:#334155; --accent:#2563eb; }
  body.theme-light { --bg:#f8fafc; --card:#ffffff; --text:#0f172a; --muted:#475569; --border:#cbd5e1; --accent:#1d4ed8; }
  body.theme-hc { --bg:#000000; --card:#111111; --text:#ffffff; --muted:#fde047; --border:#ffffff; --accent:#facc15; }
  body { font-family: Arial, sans-serif; background: var(--bg); color: var(--text); margin: 0; padding: 14px; }
  .top { display: flex; flex-wrap: wrap; gap: 8px; justify-content: space-between; margin-bottom: 12px; }
  .nav { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; }
  .nav-btn, .nav button, select { padding: 7px 10px; border-radius: 8px; border: 1px solid var(--border); background: var(--card); color: var(--text); text-decoration: none; font-size: 12px; cursor: pointer; }
  .panel { background: var(--card); border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px; margin-bottom: 12px; font-size: 12px; }
  .dropzone { border: 2px dashed var(--border); border-radius: 10px; padding: 12px; text-align: center; margin-bottom: 12px; background: var(--card); }
  .grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(175px, 1fr)); gap: 12px; }
  .card { background: var(--card); border: 1px solid var(--border); border-radius: 10px; padding: 10px; display: flex; flex-direction: column; justify-content: space-between; gap: 8px; }
  .preview { height: 115px; display: flex; align-items: center; justify-content: center; background: rgba(0,0,0,0.25); border-radius: 8px; overflow: hidden; }
  .thumb { width: 100%; height: 100%; object-fit: cover; }
  .icon { font-size: 38px; }
  .title { font-size: 13px; font-weight: bold; color: var(--text); text-decoration: none; word-break: break-word; display: block; }
  .meta { font-size: 11px; color: var(--muted); margin-top: 2px; }
  .btns { display: flex; gap: 5px; align-items: center; justify-content: flex-end; flex-wrap: wrap; }
  .mini { padding: 4px 7px; font-size: 11px; border-radius: 6px; border: 1px solid var(--border); background: rgba(100,116,139,0.2); color: var(--text); text-decoration: none; cursor: pointer; }
  .mini.del { background: #7f1d1d; border-color: #dc2626; color: #fff; }
  .session-banner { grid-column: 1 / -1; background: var(--card); border-left: 4px solid var(--accent); padding: 8px 12px; font-weight: bold; font-size: 12px; border-radius: 6px; }
  .empty { background: var(--card); border: 1px dashed var(--border); padding: 24px; border-radius: 10px; text-align: center; color: var(--muted); grid-column: 1 / -1; }
</style>
</head>
<body>
  <div class="top">
    <div class="nav">
      ${if (!kioskMode) """
      <a class="nav-btn" href="/">🏠 Root</a>$upButton
      <a class="nav-btn" href="/?path=DCIM">📷 DCIM</a>
      <a class="nav-btn" href="/?path=Pictures">🖼️ Pictures</a>
      <a class="nav-btn" href="/?path=${urlEncode(currentRel)}&view=timeline">🕒 Timeline (#5)</a>
      <a class="nav-btn" href="/?view=trash">🗑️ Sampah ($TRASH_FOLDER_NAME)</a>
      """ else ""}
      $kioskToggle
    </div>
    <div class="nav">
      <select id="themeSel" onchange="setTheme(this.value)">
        <option value="dark">Tema Gelap</option>
        <option value="light">Tema Terang</option>
        <option value="hc">Kontras Tinggi</option>
      </select>
      ${if (!kioskMode) """<form method="POST" action="/logout" style="display:inline;"><button type="submit">🔒 Kunci PIN</button></form>""" else ""}
    </div>
  </div>

  ${if (!kioskMode) """
  <div class="panel">
    <div><b>Kesehatan HP #2:</b> ${escapeHtml(getSystemHealthSummary())}</div>
    <div style="margin-top:4px;color:var(--muted);"><b>Riwayat:</b> ${escapeHtml(historyRows)}</div>
    ${if (lastAnnouncement.isNotBlank()) """<div style="margin-top:4px;"><b>Pengumuman Terakhir ($lastAnnouncementAt):</b> ${escapeHtml(lastAnnouncement)}</div>""" else ""}
  </div>

  $scanPanelHtml

  <div class="panel">
    <b>Path:</b> /${escapeHtml(currentRel)} &nbsp;|&nbsp;
    <select onchange="goFilter('sort', this.value)">
      <option value="name" ${if (sortMode=="name") "selected" else ""}>Urut: Nama</option>
      <option value="largest" ${if (sortMode=="largest") "selected" else ""}>Urut: Terbesar (#60)</option>
      <option value="oldest" ${if (sortMode=="oldest") "selected" else ""}>Urut: Terlama (#61)</option>
      <option value="newest" ${if (sortMode=="newest") "selected" else ""}>Urut: Terbaru</option>
    </select>
    <select onchange="goFilter('orient', this.value)">
      <option value="all" ${if (orientFilter=="all") "selected" else ""}>Orientasi: Semua</option>
      <option value="portrait" ${if (orientFilter=="portrait") "selected" else ""}>Portrait</option>
      <option value="landscape" ${if (orientFilter=="landscape") "selected" else ""}>Landscape</option>
      <option value="square" ${if (orientFilter=="square") "selected" else ""}>Square</option>
    </select>
    <button onclick="goFilter('session', '${if (sessionGroup) "0" else "1"}')">${if (sessionGroup) "Sesi: ON" else "Sesi: OFF (#95)"}</button>
    <a class="nav-btn" href="/?path=${urlEncode(currentRel)}&scan=sha256">🔍 Duplikat SHA-256 (#1)</a>
    <a class="nav-btn" href="/?path=${urlEncode(currentRel)}&scan=dhash">👁️ Mirip dHash (#2)</a>
    <button onclick="toggleAllChecks(true)">☑️ Pilih Semua</button>
    <button onclick="toggleAllChecks(false)">☐ Batal Pilih</button>
    <button onclick="deleteSelectedBatch()">🗑️ Hapus Terpilih</button>
    <button onclick="downloadSelectedZip()">📦 Unduh ZIP (#28)</button>
  </div>

  <div class="dropzone" id="dropzone">
    <b>Upload / Drag &amp; Drop File (#27):</b>
    <input type="file" id="fileInput" multiple>
    <label><input type="checkbox" id="autoTs"> Nama YYYYMMDD_HHMMSS (#52)</label>
    <button onclick="uploadFiles()">Upload</button>
    <progress id="upProg" value="0" max="100" style="width:180px;vertical-align:middle;"></progress>
    <span id="upStatus"></span>
  </div>

  <div class="panel">
    <b>Kontrol Jarak Jauh &amp; Tools:</b>
    <button onclick="postJson('/device/snap?path=' + encodeURIComponent(curPath))">📸 Ambil Foto (#29)</button>
    <button onclick="postJson('/device/torch?on=1')">🔦 Senter ON</button>
    <button onclick="postJson('/device/torch?on=0')">🔦 Senter OFF</button>
    <input type="text" id="annInput" placeholder="Pesan ke layar HP #2..." style="padding:5px;border-radius:6px;border:1px solid var(--border);background:var(--bg);color:var(--text);">
    <button onclick="sendAnnounce()">📢 Kirim Pesan (#32)</button>
    <button onclick="cleanupJunk(false)">🧹 Pratinjau Junk (#26)</button>
    <button onclick="cleanupJunk(true)">🧹 Bersihkan Junk</button>
    <input type="text" id="renPrefix" placeholder="Awalan" style="width:75px;padding:5px;border-radius:6px;border:1px solid var(--border);background:var(--bg);color:var(--text);">
    <input type="text" id="renSuffix" placeholder="Akhiran" style="width:75px;padding:5px;border-radius:6px;border:1px solid var(--border);background:var(--bg);color:var(--text);">
    <button onclick="bulkRename(false)">✏️ Pratinjau Rename (#53)</button>
    <button onclick="bulkRename(true)">✏️ Terapkan Rename</button>
  </div>
  """ else ""}

  <div class="grid">$cardsHtml</div>

<script>
const curPath = "${escapeJson(currentRel)}";
const curSort = "${escapeJson(sortMode)}";
const curOrient = "${escapeJson(orientFilter)}";
const curSession = "${if (sessionGroup) "1" else "0"}";

function applySavedTheme() {
  const t = localStorage.getItem('theme_1901') || 'dark';
  document.body.classList.remove('theme-light', 'theme-hc');
  if (t === 'light') document.body.classList.add('theme-light');
  if (t === 'hc') document.body.classList.add('theme-hc');
  const sel = document.getElementById('themeSel');
  if (sel) sel.value = t;
}
function setTheme(t) {
  localStorage.setItem('theme_1901', t);
  applySavedTheme();
}
applySavedTheme();

function goFilter(key, val) {
  const params = new URLSearchParams({
    path: curPath,
    sort: key === 'sort' ? val : curSort,
    orient: key === 'orient' ? val : curOrient,
    session: key === 'session' ? val : curSession
  });
  location.href = '/?' + params.toString();
}

function toggleAllChecks(checked) {
  document.querySelectorAll('.batch-chk').forEach(el => { el.checked = checked; });
}

async function postJson(url, confirmMsg) {
  if (confirmMsg && !confirm(confirmMsg)) return;
  const res = await fetch(url, { method: 'POST' });
  const data = await res.json().catch(() => ({}));
  alert(data.message || (res.ok ? 'Berhasil' : 'Gagal'));
  if (res.ok) location.reload();
}

function moveToTrash(encPath, name) {
  postJson('/trash/move?path=' + encPath, 'Pindahkan "' + name + '" ke /$TRASH_FOLDER_NAME?');
}

async function deleteSelectedBatch() {
  const checked = Array.from(document.querySelectorAll('.batch-chk:checked')).map(el => el.value);
  if (!checked.length) { alert('Centang minimal 1 file/folder dulu.'); return; }
  if (!confirm('Pindahkan ' + checked.length + ' item terpilih ke /$TRASH_FOLDER_NAME?')) return;
  const res = await fetch('/trash/move-batch', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: 'paths=' + encodeURIComponent(checked.join('|'))
  });
  const data = await res.json().catch(() => ({}));
  alert(data.message || (res.ok ? 'Berhasil' : 'Gagal'));
  if (res.ok) location.reload();
}

function convertImg(encPath, fmt) {
  postJson('/tools/convert-image?path=' + encPath + '&fmt=' + fmt);
}

function downloadSelectedZip() {
  const checked = Array.from(document.querySelectorAll('.batch-chk:checked')).map(el => el.value);
  if (!checked.length) { alert('Centang minimal 1 file/folder dulu.'); return; }
  location.href = '/zip-batch?paths=' + encodeURIComponent(checked.join('|'));
}

function uploadFiles() {
  const input = document.getElementById('fileInput');
  if (!input || !input.files.length) { alert('Pilih file dulu.'); return; }
  const ts = document.getElementById('autoTs')?.checked ? '1' : '0';
  const fd = new FormData();
  for (const f of input.files) fd.append('files', f, f.name);
  const xhr = new XMLHttpRequest();
  xhr.open('POST', '/upload?path=' + encodeURIComponent(curPath) + '&timestamp=' + ts);
  xhr.upload.onprogress = (e) => {
    if (e.lengthComputable) {
      document.getElementById('upProg').value = Math.round((e.loaded / e.total) * 100);
    }
  };
  xhr.onload = () => {
    const d = JSON.parse(xhr.responseText || '{}');
    document.getElementById('upStatus').textContent = d.message || 'Selesai';
    if (xhr.status === 200) setTimeout(() => location.reload(), 600);
  };
  xhr.send(fd);
}

const dz = document.getElementById('dropzone');
if (dz) {
  dz.addEventListener('dragover', (e) => { e.preventDefault(); });
  dz.addEventListener('drop', (e) => {
    e.preventDefault();
    if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files.length) {
      document.getElementById('fileInput').files = e.dataTransfer.files;
      uploadFiles();
    }
  });
}

function sendAnnounce() {
  const msg = document.getElementById('annInput').value.trim();
  if (!msg) return;
  postJson('/device/announce?msg=' + encodeURIComponent(msg));
}

function cleanupJunk(apply) {
  postJson('/tools/cleanup-junk?path=' + encodeURIComponent(curPath) + '&apply=' + (apply ? '1' : '0'));
}

function bulkRename(apply) {
  const p = encodeURIComponent(document.getElementById('renPrefix').value || '');
  const s = encodeURIComponent(document.getElementById('renSuffix').value || '');
  postJson('/tools/bulk-rename?path=' + encodeURIComponent(curPath) + '&prefix=' + p + '&suffix=' + s + '&apply=' + (apply ? '1' : '0'));
}
</script>
</body>
</html>
        """.trimIndent()
    }

    private fun sendThumbnailResponse(output: BufferedOutputStream, file: File) {
        val acquired = try {
            thumbPermit.tryAcquire(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        try {
            val maxSide = if (isThermalThrottlingActive()) 160 else 240
            val quality = if (isThermalThrottlingActive()) 60 else 75
            val bitmap: Bitmap? = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ThumbnailUtils.createImageThumbnail(file, android.util.Size(maxSide, maxSide), null)
                } else {
                    @Suppress("DEPRECATION")
                    ThumbnailUtils.extractThumbnail(BitmapFactory.decodeFile(file.absolutePath), maxSide, maxSide)
                }
            } catch (_: Exception) {
                null
            }

            if (bitmap == null) {
                sendFileResponse(output, file, inline = true, rangeHeader = null)
                return
            }

            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            bitmap.recycle()
            val bytes = baos.toByteArray()

            val headers = listOf(
                "Content-Type: image/jpeg",
                "Content-Length: ${bytes.size}",
                "Cache-Control: public, max-age=60"
            )
            writeHttpHead(output, 200, headers)
            output.write(bytes)
            output.flush()
        } catch (_: Exception) {
        } finally {
            if (acquired) thumbPermit.release()
        }
    }

    private fun sendFileResponse(
        output: BufferedOutputStream,
        file: File,
        inline: Boolean,
        rangeHeader: String?
    ) {
        val mime = guessMimeType(file.name)
        val dispType = if (inline) "inline" else "attachment"
        val totalLen = file.length()

        if (inline && rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(",").trim()
            val dashIdx = spec.indexOf('-')
            if (dashIdx >= 0) {
                val startStr = spec.substring(0, dashIdx).trim()
                val endStr = spec.substring(dashIdx + 1).trim()
                val start = startStr.toLongOrNull() ?: 0L
                val end = if (endStr.isNotEmpty()) {
                    (endStr.toLongOrNull() ?: (totalLen - 1L)).coerceAtMost(totalLen - 1L)
                } else {
                    totalLen - 1L
                }
                if (start >= 0L && start <= end && end < totalLen) {
                    val partLen = end - start + 1L
                    val headers = listOf(
                        "Content-Type: $mime",
                        "Accept-Ranges: bytes",
                        "Content-Range: bytes $start-$end/$totalLen",
                        "Content-Length: $partLen",
                        "Content-Disposition: $dispType; filename=\"${file.name.replace("\"", "_")}\""
                    )
                    writeHttpHead(output, 206, headers)
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(start)
                        val buf = ByteArray(64 * 1024)
                        var remaining = partLen
                        while (remaining > 0L) {
                            val toRead = minOf(remaining, buf.size.toLong()).toInt()
                            val n = raf.read(buf, 0, toRead)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            remaining -= n.toLong()
                        }
                    }
                    output.flush()
                    return
                }
            }
        }

        val headers = listOf(
            "Content-Type: $mime",
            "Accept-Ranges: bytes",
            "Content-Length: $totalLen",
            "Content-Disposition: $dispType; filename=\"${file.name.replace("\"", "_")}\""
        )
        writeHttpHead(output, 200, headers)
        FileInputStream(file).use { fis ->
            fis.copyTo(output, bufferSize = 64 * 1024)
        }
        output.flush()
    }

    private fun sendHtmlResponse(output: BufferedOutputStream, statusCode: Int, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        val headers = listOf(
            "Content-Type: text/html; charset=utf-8",
            "Content-Length: ${bytes.size}",
            "Cache-Control: no-store"
        )
        writeHttpHead(output, statusCode, headers)
        output.write(bytes)
        output.flush()
    }

    private fun sendTextResponse(output: BufferedOutputStream, statusCode: Int, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val headers = listOf(
            "Content-Type: text/plain; charset=utf-8",
            "Content-Length: ${bytes.size}"
        )
        writeHttpHead(output, statusCode, headers)
        output.write(bytes)
        output.flush()
    }

    private fun sendRedirectResponse(output: BufferedOutputStream, statusCode: Int, extraHeaders: List<String>) {
        val headers = mutableListOf("Content-Length: 0")
        headers.addAll(extraHeaders)
        writeHttpHead(output, statusCode, headers)
        output.flush()
    }

    private fun sendJsonOk(output: BufferedOutputStream, message: String) {
        val json = """{"ok":true,"message":"${escapeJson(message)}"}"""
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val headers = listOf(
            "Content-Type: application/json; charset=utf-8",
            "Content-Length: ${bytes.size}"
        )
        writeHttpHead(output, 200, headers)
        output.write(bytes)
        output.flush()
    }

    private fun sendJsonError(output: BufferedOutputStream, statusCode: Int, message: String) {
        val json = """{"ok":false,"message":"${escapeJson(message)}"}"""
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val headers = listOf(
            "Content-Type: application/json; charset=utf-8",
            "Content-Length: ${bytes.size}"
        )
        writeHttpHead(output, statusCode, headers)
        output.write(bytes)
        output.flush()
    }

    private fun writeHttpHead(output: BufferedOutputStream, statusCode: Int, headers: List<String>) {
        val statusText = when (statusCode) {
            200 -> "OK"
            206 -> "Partial Content"
            302 -> "Found"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            504 -> "Gateway Timeout"
            else -> "OK"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $statusCode $statusText\r\n")
        for (h in headers) {
            sb.append(h).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
    }

    private fun parseHttpRequest(input: InputStream): HttpRequest? {
        val requestLine = readAsciiLine(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(" ")
        if (parts.size < 2) return null

        val method = parts[0].uppercase(Locale.ROOT)
        val fullTarget = parts[1]
        val qIdx = fullTarget.indexOf('?')
        val rawPath = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
        val rawQuery = if (qIdx >= 0) fullTarget.substring(qIdx + 1) else ""

        val path = urlDecode(rawPath)
        val query = parseQueryString(rawQuery)
        val headers = LinkedHashMap<String, String>()

        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                val v = line.substring(colon + 1).trim()
                headers[k] = v
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 64 * 1024 * 1024) ?: 0
        val body = if (contentLength > 0) {
            readExactBytes(input, contentLength)
        } else {
            ByteArray(0)
        }

        return HttpRequest(method, path, query, headers, body)
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buffer.size() == 0) null else buffer.toString(StandardCharsets.ISO_8859_1.name())
            }
            if (b == '\n'.code) {
                val str = buffer.toString(StandardCharsets.ISO_8859_1.name())
                return str.removeSuffix("\r")
            }
            buffer.write(b)
            if (buffer.size() > 16384) {
                return buffer.toString(StandardCharsets.ISO_8859_1.name())
            }
        }
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var readSoFar = 0
        while (readSoFar < length) {
            val n = input.read(out, readSoFar, length - readSoFar)
            if (n <= 0) break
            readSoFar += n
        }
        return out.copyOf(readSoFar)
    }

    private fun parseQueryString(rawQuery: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (rawQuery.isBlank()) return map
        for (pair in rawQuery.split("&")) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            if (eq >= 0) {
                val k = urlDecode(pair.substring(0, eq))
                val v = urlDecode(pair.substring(eq + 1))
                map[k] = v
            } else {
                map[urlDecode(pair)] = ""
            }
        }
        return map
    }

    private fun extractFormValue(body: ByteArray, key: String): String? {
        if (body.isEmpty()) return null
        val text = String(body, StandardCharsets.UTF_8)
        return parseQueryString(text)[key]
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, start: Int): Int {
        if (needle.isEmpty() || start < 0) return -1
        val limit = haystack.size - needle.size
        var i = start
        while (i <= limit) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
            i++
        }
        return -1
    }

    private fun moveRecursive(source: File, target: File): Boolean {
        if (source.renameTo(target)) return true
        return if (copyRecursive(source, target)) deleteRecursive(source) else false
    }

    private fun copyRecursive(source: File, target: File): Boolean {
        return try {
            if (source.isDirectory) {
                if (!target.exists() && !target.mkdirs()) return false
                for (child in source.listFiles() ?: emptyArray()) {
                    if (!copyRecursive(child, File(target, child.name))) return false
                }
                true
            } else {
                target.parentFile?.mkdirs()
                FileInputStream(source).use { input ->
                    FileOutputStream(target).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun deleteRecursive(target: File): Boolean {
        if (!target.exists()) return true
        if (target.isDirectory) {
            for (child in target.listFiles() ?: emptyArray()) {
                if (!deleteRecursive(child)) return false
            }
        }
        return target.delete()
    }

    private fun notifyMediaScanner(file: File) {
        try {
            @Suppress("DEPRECATION")
            sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(file)))
        } catch (_: Exception) {
        }
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun urlDecode(value: String): String =
        try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }

    private fun isImageFile(file: File): Boolean {
        val ext = file.extension.lowercase(Locale.ROOT)
        return ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    }

    private fun isVideoFile(file: File): Boolean {
        val ext = file.extension.lowercase(Locale.ROOT)
        return ext in setOf("mp4", "mkv", "webm", "3gp", "mov", "avi")
    }

    private fun isAudioFile(file: File): Boolean {
        val ext = file.extension.lowercase(Locale.ROOT)
        return ext in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac")
    }

    private fun guessMimeType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "m4a", "aac" -> "audio/mp4"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "txt", "log", "csv" -> "text/plain; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            else -> "application/octet-stream"
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun escapeJson(text: String): String = text
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun getLocalIpAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "0.0.0.0"
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                if (!intf.isUp || intf.isLoopback) continue
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("169.254.")) return ip
                    }
                }
            }
            "0.0.0.0"
        } catch (_: Exception) {
            "0.0.0.0"
        }
    }
}