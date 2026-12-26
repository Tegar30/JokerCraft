package dev.localbridge.launcher.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.TransactionTooLargeException
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import dev.localbridge.launcher.R
import dev.localbridge.launcher.data.LogExporter
import dev.localbridge.launcher.game.CheckItem
import dev.localbridge.launcher.game.CheckStatus
import dev.localbridge.launcher.game.GameRegion
import dev.localbridge.launcher.game.GameResourceChecker
import dev.localbridge.launcher.game.ResourceCheckMode
import dev.localbridge.launcher.game.ResourceCheckReport
import dev.localbridge.launcher.net.PortProbe
import dev.localbridge.launcher.service.ServerForegroundService
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ResourceCheckBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun provideResourceChecker(region: GameRegion): GameResourceChecker
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val checkExecutor = Executors.newSingleThreadExecutor()
    private val cancelFlag = AtomicBoolean(false)
    private val executorBusy = AtomicBoolean(false)
    private val activeRunId = AtomicInteger(0)
    private var watchdogRunnable: Runnable? = null

    @Volatile
    private var isCheckRunning = false

    @Volatile
    private var lastReportText: String? = null

    private var tvRegion: TextView? = null
    private var tvSummaryOk: TextView? = null
    private var tvSummaryWarn: TextView? = null
    private var tvSummaryFail: TextView? = null
    private var tvCheckModeBadge: TextView? = null
    private var tvAuditStatusNote: TextView? = null
    private var layoutProgress: LinearLayout? = null
    private var progressBar: ProgressBar? = null
    private var tvProgressLabel: TextView? = null
    private var containerItems: LinearLayout? = null
    private var btnStandard: MaterialButton? = null
    private var btnFull: MaterialButton? = null
    private var btnCancel: MaterialButton? = null
    private var btnCopyReport: MaterialButton? = null

    private val selectedRegion: GameRegion
        get() = GameRegion.fromId(arguments?.getString(ARG_REGION_ID))

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.bottom_sheet_resource_check, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        tvRegion = view.findViewById(R.id.tvResourceCheckRegion)
        tvSummaryOk = view.findViewById(R.id.tvSummaryOk)
        tvSummaryWarn = view.findViewById(R.id.tvSummaryWarn)
        tvSummaryFail = view.findViewById(R.id.tvSummaryFail)
        tvCheckModeBadge = view.findViewById(R.id.tvCheckModeBadge)
        tvAuditStatusNote = view.findViewById(R.id.tvAuditStatusNote)
        layoutProgress = view.findViewById(R.id.layoutCheckProgress)
        progressBar = view.findViewById(R.id.progressResourceCheck)
        tvProgressLabel = view.findViewById(R.id.tvResourceCheckProgress)
        containerItems = view.findViewById(R.id.containerResourceItems)
        btnStandard = view.findViewById(R.id.btnRunStandardCheck)
        btnFull = view.findViewById(R.id.btnRunFullCheck)
        btnCancel = view.findViewById(R.id.btnCancelResourceCheck)
        btnCopyReport = view.findViewById(R.id.btnCopyResourceReport)

        tvRegion?.text = selectedRegion.label
        view.findViewById<ImageButton>(R.id.btnCloseResourceCheck)?.setOnClickListener {
            dismissAllowingStateLoss()
        }
        btnStandard?.setOnClickListener {
            startCheck(ResourceCheckMode.STANDARD)
        }
        btnFull?.setOnClickListener {
            startCheck(ResourceCheckMode.FULL)
        }
        btnCancel?.setOnClickListener {
            cancelFlag.set(true)
            clearWatchdog()
            tvProgressLabel?.text = context?.getString(R.string.resource_check_cancelling).orEmpty()
            btnCancel?.isEnabled = false
            val cancelledRunId = activeRunId.get()
            if (isCheckRunning) {
                // If an underlying Binder call refuses to return, unlock the UI after a brief grace window.
                val cancelUnlock = Runnable {
                    if (cancelledRunId == activeRunId.get() && isCheckRunning) {
                        activeRunId.incrementAndGet()
                        isCheckRunning = false
                        val ctx = context
                        if (isAdded && view != null && ctx != null) {
                            setRunningUi(running = false, mode = ResourceCheckMode.STANDARD)
                            tvProgressLabel?.text = ctx.getString(R.string.resource_check_cancelled)
                            layoutProgress?.visibility = View.VISIBLE
                        }
                    }
                }
                watchdogRunnable = cancelUnlock
                mainHandler.postDelayed(cancelUnlock, CANCEL_UNLOCK_GRACE_MS)
            }
        }
        btnCopyReport?.setOnClickListener {
            copyLastReportToClipboard()
        }

        updateAuditNote(selectedRegion)
        startCheck(ResourceCheckMode.STANDARD)
    }

    override fun onDismiss(dialog: DialogInterface) {
        cancelFlag.set(true)
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        cancelFlag.set(true)
        activeRunId.incrementAndGet()
        clearWatchdog()
        mainHandler.removeCallbacksAndMessages(null)
        tvRegion = null
        tvSummaryOk = null
        tvSummaryWarn = null
        tvSummaryFail = null
        tvCheckModeBadge = null
        tvAuditStatusNote = null
        layoutProgress = null
        progressBar = null
        tvProgressLabel = null
        containerItems = null
        btnStandard = null
        btnFull = null
        btnCancel = null
        btnCopyReport = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        checkExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startCheck(mode: ResourceCheckMode) {
        if (isCheckRunning) return
        if (!executorBusy.compareAndSet(false, true)) {
            val ctx = context
            if (isAdded && view != null && ctx != null) {
                tvProgressLabel?.text = ctx.getString(R.string.resource_check_previous_stopping)
                layoutProgress?.visibility = View.VISIBLE
            }
            return
        }
        val host = activity as? Host ?: run {
            executorBusy.set(false)
            return
        }
        val appContext = context?.applicationContext ?: run {
            executorBusy.set(false)
            return
        }
        val region = selectedRegion
        // Build checker before entering background thread so no Activity reference is captured.
        val checker = try {
            host.provideResourceChecker(region)
        } catch (t: Throwable) {
            executorBusy.set(false)
            val ctx = context
            if (isAdded && view != null && ctx != null) {
                setRunningUi(running = false, mode = mode)
                tvProgressLabel?.text = ctx.getString(
                    R.string.resource_check_error,
                    sanitizeErrorSummary(t),
                )
                layoutProgress?.visibility = View.VISIBLE
            }
            return
        }
        val activeCodeDir = File(appContext.filesDir, "server_code/active")
        val dataDir = File(appContext.filesDir, "user_data")
        val logsDir = File(appContext.filesDir, "logs")

        val runId = activeRunId.incrementAndGet()
        cancelFlag.set(false)
        clearWatchdog()
        isCheckRunning = true
        setRunningUi(running = true, mode = mode)
        updateAuditNote(region)

        val watchdogTimeoutMs = if (mode == ResourceCheckMode.FULL) {
            FULL_WATCHDOG_TIMEOUT_MS
        } else {
            STANDARD_WATCHDOG_TIMEOUT_MS
        }
        val watchdog = Runnable {
            if (runId != activeRunId.get() || !isCheckRunning) return@Runnable
            cancelFlag.set(true)
            activeRunId.incrementAndGet()
            isCheckRunning = false
            val ctx = context
            if (!isAdded || view == null || ctx == null) return@Runnable
            setRunningUi(running = false, mode = mode)
            tvProgressLabel?.text = if (mode == ResourceCheckMode.FULL) {
                ctx.getString(R.string.resource_check_error, "Timed out after 90s (Shizuku may be slow or unresponsive)")
            } else {
                ctx.getString(R.string.resource_check_timeout)
            }
            layoutProgress?.visibility = View.VISIBLE
        }
        watchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, watchdogTimeoutMs)

        try {
            checkExecutor.execute {
                try {
                    // Opportunistically request a fresh snapshot if server is live and script exists.
                    if (File(activeCodeDir, "admin_data_audit.py").isFile) {
                        val cacheFile = File(dataDir, GameResourceChecker.DATA_AUDIT_CACHE_FILE)
                        if (!cacheFile.isFile && PortProbe.checkAll().allUp) {
                            runCatching { ServerForegroundService.requestDataAudit(appContext) }
                        }
                    }

                    val report = when (mode) {
                        ResourceCheckMode.STANDARD -> {
                            checker.runStandardCheck(
                                region = region,
                                activeCodeDir = activeCodeDir,
                                dataDir = dataDir,
                                isCancelled = cancelFlag,
                                onProgress = { pct, label -> postProgress(runId, pct, label) },
                            )
                        }
                        ResourceCheckMode.FULL -> {
                            checker.runFullCheck(
                                region = region,
                                activeCodeDir = activeCodeDir,
                                dataDir = dataDir,
                                isCancelled = cancelFlag,
                                onProgress = { pct, label -> postProgress(runId, pct, label) },
                            )
                        }
                    }

                    if (runId != activeRunId.get()) return@execute
                    val rendered = GameResourceChecker.renderReportText(report)
                    lastReportText = rendered
                    saveLastReportToCache(logsDir, rendered)

                    mainHandler.post {
                        if (runId != activeRunId.get()) return@post
                        clearWatchdog()
                        isCheckRunning = false
                        if (!isAdded || view == null) return@post
                        setRunningUi(running = false, mode = mode)
                        renderReport(report)
                        updateAuditNote(region)
                    }
                } catch (t: Throwable) {
                    mainHandler.post {
                        if (runId != activeRunId.get()) return@post
                        clearWatchdog()
                        isCheckRunning = false
                        val ctx = context
                        if (!isAdded || view == null || ctx == null) return@post
                        setRunningUi(running = false, mode = mode)
                        tvProgressLabel?.text = ctx.getString(R.string.resource_check_error, sanitizeErrorSummary(t))
                        layoutProgress?.visibility = View.VISIBLE
                    }
                } finally {
                    executorBusy.set(false)
                }
            }
        } catch (e: RejectedExecutionException) {
            executorBusy.set(false)
            clearWatchdog()
            isCheckRunning = false
            val ctx = context
            if (isAdded && view != null && ctx != null) {
                setRunningUi(running = false, mode = mode)
                tvProgressLabel?.text = ctx.getString(
                    R.string.resource_check_error,
                    sanitizeErrorSummary(e),
                )
                layoutProgress?.visibility = View.VISIBLE
            }
        } catch (t: Throwable) {
            executorBusy.set(false)
            clearWatchdog()
            isCheckRunning = false
            val ctx = context
            if (isAdded && view != null && ctx != null) {
                setRunningUi(running = false, mode = mode)
                tvProgressLabel?.text = ctx.getString(
                    R.string.resource_check_error,
                    sanitizeErrorSummary(t),
                )
                layoutProgress?.visibility = View.VISIBLE
            }
        }
    }

    private fun clearWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    private fun postProgress(runId: Int, percent: Int, label: String) {
        mainHandler.post {
            if (runId != activeRunId.get() || !isAdded || view == null) return@post
            progressBar?.progress = percent.coerceIn(0, 100)
            tvProgressLabel?.text = label
        }
    }

    private fun setRunningUi(running: Boolean, mode: ResourceCheckMode) {
        val ctx = context ?: return
        btnStandard?.isEnabled = !running
        btnFull?.isEnabled = !running
        btnCopyReport?.isEnabled = !running && !lastReportText.isNullOrBlank()
        layoutProgress?.visibility = if (running) View.VISIBLE else View.GONE
        progressBar?.progress = if (running) 5 else 100
        tvProgressLabel?.text = when {
            !running -> ""
            mode == ResourceCheckMode.FULL -> ctx.getString(R.string.resource_check_running_full)
            else -> ctx.getString(R.string.resource_check_running_standard)
        }
        btnCancel?.visibility = if (running) View.VISIBLE else View.GONE
        btnCancel?.isEnabled = running
    }

    private fun renderReport(report: ResourceCheckReport) {
        val ctx = context ?: return
        tvSummaryOk?.text = ctx.getString(R.string.resource_check_ok_count, report.summary.okCount)
        tvSummaryWarn?.text = ctx.getString(R.string.resource_check_warn_count, report.summary.warnCount)
        tvSummaryFail?.text = ctx.getString(R.string.resource_check_fail_count, report.summary.failCount)
        tvCheckModeBadge?.text = when {
            report.cancelled -> ctx.getString(R.string.resource_check_mode_cancelled)
            report.mode == ResourceCheckMode.FULL -> ctx.getString(R.string.resource_check_mode_full)
            else -> ctx.getString(R.string.resource_check_mode_standard)
        }

        val container = containerItems ?: return
        val inflater = LayoutInflater.from(ctx)
        container.removeAllViews()

        for (item in report.items) {
            try {
                container.addView(buildItemView(inflater, container, item))
            } catch (_: Throwable) {
            }
        }
        btnCopyReport?.isEnabled = !lastReportText.isNullOrBlank()
    }

    private fun buildItemView(
        inflater: LayoutInflater,
        parent: ViewGroup,
        item: CheckItem,
    ): View {
        val row = inflater.inflate(R.layout.item_resource_check, parent, false)
        val badge = row.findViewById<TextView>(R.id.tvItemStatusBadge)
        val title = row.findViewById<TextView>(R.id.tvItemTitle)
        val message = row.findViewById<TextView>(R.id.tvItemMessage)
        val details = row.findViewById<TextView>(R.id.tvItemDetails)

        val ctx = row.context
        when (item.status) {
            CheckStatus.OK -> {
                badge.text = "OK"
                badge.setBackgroundResource(R.drawable.bg_pill_green)
                badge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_green_text))
            }
            CheckStatus.WARN -> {
                badge.text = "WARN"
                badge.setBackgroundResource(R.drawable.bg_pill_yellow)
                badge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_yellow))
            }
            CheckStatus.FAIL -> {
                badge.text = "FAIL"
                badge.setBackgroundResource(R.drawable.bg_pill_red)
                badge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_red_text))
            }
        }
        title.text = item.title
        message.text = item.message

        if (item.details.isNotEmpty()) {
            val formatted = item.details.entries
                .take(MAX_VISIBLE_DETAIL_LINES)
                .joinToString("\n") { (k, v) -> "$k: ${v.take(MAX_DETAIL_VALUE_CHARS)}" }
            details.text = formatted
            details.visibility = View.VISIBLE
        } else {
            details.visibility = View.GONE
        }
        return row
    }

    private fun updateAuditNote(region: GameRegion) {
        val appContext = context?.applicationContext ?: return
        val noteView = tvAuditStatusNote ?: return
        val activeCodeDir = File(appContext.filesDir, "server_code/active")
        val dataDir = File(appContext.filesDir, "user_data")
        val scriptExists = File(activeCodeDir, "admin_data_audit.py").isFile
        val cacheExists = File(dataDir, GameResourceChecker.DATA_AUDIT_CACHE_FILE).isFile

        val noteText = when {
            !scriptExists -> appContext.getString(R.string.resource_check_audit_missing_bundle)
            !cacheExists -> appContext.getString(R.string.resource_check_audit_pending_server, region.label)
            else -> null
        }
        if (noteText != null) {
            noteView.text = noteText
            noteView.visibility = View.VISIBLE
        } else {
            noteView.visibility = View.GONE
        }
    }

    private fun copyLastReportToClipboard() {
        val text = lastReportText ?: return
        val appContext = context?.applicationContext ?: return
        try {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return
            cm.setPrimaryClip(ClipData.newPlainText("resource_check_report", text))
            Toast.makeText(appContext, R.string.resource_check_report_copied, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            showClipboardErrorToast(appContext)
        }
    }

    private fun showClipboardErrorToast(appContext: Context) {
        try {
            Toast.makeText(appContext, "Could not copy report to clipboard.", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    private fun saveLastReportToCache(logsDir: File, sanitizedReport: String) {
        try {
            logsDir.mkdirs()
            val bounded = if (sanitizedReport.length > MAX_CACHED_REPORT_CHARS) {
                sanitizedReport.take(MAX_CACHED_REPORT_CHARS) + "\n...[truncated]"
            } else {
                sanitizedReport
            }
            val safeText = LogExporter.sanitizeLogText(bounded)
            val target = File(logsDir, LAST_REPORT_FILE_NAME)
            val tmp = File(logsDir, ".$LAST_REPORT_FILE_NAME.tmp")
            tmp.writeText(safeText, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun sanitizeErrorSummary(t: Throwable): String {
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return LogExporter.sanitizeLogText(raw).take(MAX_ERROR_SUMMARY_CHARS)
    }

    companion object {
        const val TAG = "ResourceCheckBottomSheet"
        const val LAST_REPORT_FILE_NAME = "last_resource_check.txt"
        private const val ARG_REGION_ID = "region_id"
        private const val MAX_CACHED_REPORT_CHARS = 64 * 1024
        private const val MAX_VISIBLE_DETAIL_LINES = 8
        private const val MAX_DETAIL_VALUE_CHARS = 240
        private const val MAX_ERROR_SUMMARY_CHARS = 180
        private const val STANDARD_WATCHDOG_TIMEOUT_MS = 15_000L
        private const val FULL_WATCHDOG_TIMEOUT_MS = 90_000L
        private const val CANCEL_UNLOCK_GRACE_MS = 1_500L

        fun newInstance(regionId: String): ResourceCheckBottomSheet =
            ResourceCheckBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_REGION_ID, regionId)
                }
            }
    }
}
