package com.ai.assistance.operit.util

import android.content.Context
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.R
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.StringWriter
import java.io.PrintWriter
import java.lang.reflect.Field
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ANR监控器，用于跟踪和记录可能导致ANR的主线程阻塞
 * 
 * @param context 应用上下文
 * @param coroutineScope 用于启动监控协程的作用域
 * @param tag 日志标签
 */
class AnrMonitor(
    context: Context,
    private val coroutineScope: CoroutineScope,
    private val tag: String = "AnrMonitor"
) {
    companion object {
        // 默认阈值设置
        private const val ANR_THRESHOLD_MS = 1000L     // 1秒，标准ANR阈值
        private const val WARNING_THRESHOLD_MS = 500L // 0.5秒，警告阈值
        private const val SAMPLING_INTERVAL_MS = 100L  // 100毫秒采样间隔
        private const val MAX_STACK_TRACES = 10        // 最大堆栈跟踪数
        
        // 主线程名称
        private const val MAIN_THREAD_NAME = "main"
    }
    
    private val context = context.applicationContext
    private val running = AtomicBoolean(false)
    private var heartbeatSentAt = -1L
    private var heartbeatWarned = false
    private var heartbeatDumped = false
    private val sampleLock = Any()
    private var lastSavedCount = 0
    private var monitoringJob: Job? = null
    private val mainThreadHandler = Handler(Looper.getMainLooper())
    
    // 后备方案：如果协程有问题，使用ScheduledExecutorService
    private var scheduledExecutor: ScheduledExecutorService? = null
    
    // 记录ANR次数和严重程度
    private val anrCount = AtomicInteger(0)
    private val warningCount = AtomicInteger(0)
    private val maxBlockDuration = AtomicLong(0)
    
    // 堆栈跟踪历史
    private val stackTraces = mutableListOf<Pair<Long, String>>()
    
    // 跟踪调用者信息
    private val callerInfo = ConcurrentHashMap<String, String>()
    
    // 最后一次获取到的主线程引用
    private var mainThread: Thread? = null
    
    
    /**
     * 开始ANR监控
     */
    fun start() {
        if (running.getAndSet(true)) {
            AppLogger.w(tag, "ANR监控器已经在运行中")
            return
        }
        
        AppLogger.d(tag, "启动ANR监控器")
        
        // 尝试获取主线程引用
        try {
            mainThread = getMainThread()
            AppLogger.d(tag, "已获取主线程引用: $mainThread")
        } catch (e: Exception) {
            AppLogger.e(tag, "获取主线程引用失败", e)
        }
        
        try {
            // 尝试启动协程监控
            monitoringJob = coroutineScope.launch(Dispatchers.Default) {
                while (running.get()) {
                    checkMainThreadHealth()
                    delay(SAMPLING_INTERVAL_MS)
                }
            }
        } catch (e: Exception) {
            // 如果协程启动失败，使用线程池作为备选方案
            AppLogger.e(tag, "协程启动失败，使用备选线程池监控", e)
            startUsingExecutor()
        }
    }
    
    /**
     * 使用ScheduledExecutorService开始监控（备选方案）
     */
    private fun startUsingExecutor() {
        if (scheduledExecutor == null || scheduledExecutor?.isShutdown == true) {
            scheduledExecutor = Executors.newSingleThreadScheduledExecutor { r ->
                val t = Thread(r, "AnrMonitor-Watchdog")
                t.priority = Thread.MAX_PRIORITY
                t.isDaemon = true
                t
            }
        }
        
        scheduledExecutor?.scheduleAtFixedRate({
            if (running.get()) {
                checkMainThreadHealth()
            } else {
                scheduledExecutor?.shutdown()
            }
        }, 0, SAMPLING_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }
    
    /**
     * 停止ANR监控
     */
    fun stop() {
        if (!running.getAndSet(false)) {
            return
        }
        
        AppLogger.d(tag, "停止ANR监控器，监控结果：ANR次数=${anrCount.get()}, 警告次数=${warningCount.get()}, 最长阻塞时间=${maxBlockDuration.get()}ms")
        monitoringJob?.cancel()
        scheduledExecutor?.shutdown()
        synchronized(mainThreadHandler) {
            mainThreadHandler.removeCallbacksAndMessages(null)
            heartbeatSentAt = -1L
        }
        
        // Wait off the UI thread for any in-flight sample to finish collecting its stack.
        CoroutineScope(Dispatchers.IO).launch { savePendingReport() }
    }

    // Two stops may overlap on IO. Sampling continues while the report file is written.
    @Synchronized
    private fun savePendingReport() {
        val report = synchronized(sampleLock) {
            if (anrCount.get() + warningCount.get() == lastSavedCount) return
            Report(anrCount.get(), warningCount.get(), maxBlockDuration.get(), stackTraces.toList())
        }
        if (saveAnrReport(report)) lastSavedCount = report.anrs + report.warnings
    }
    
    /**
     * 报告主线程正常响应
     */
    fun reportThreadHealthy() {
        synchronized(mainThreadHandler) { heartbeatSentAt = -1L }
    }
    
    /**
     * 报告主线程响应缓慢
     */
    fun reportSlowResponse(responseTime: Long): Unit = synchronized(sampleLock) {
        if (responseTime > WARNING_THRESHOLD_MS) {
            warningCount.incrementAndGet()
            if (responseTime > maxBlockDuration.get()) {
                maxBlockDuration.set(responseTime)
            }
            
            if (responseTime > ANR_THRESHOLD_MS) {
                val anrCount = anrCount.incrementAndGet()
                AppLogger.e(tag, "检测到可能的ANR! 响应时间: ${responseTime}ms, 这是第${anrCount}次ANR")
                captureFullThreadDump()
            } else {
                AppLogger.w(tag, "主线程响应缓慢: ${responseTime}ms")
            }
        }
    }
    
    /**
     * 添加调用者信息，帮助跟踪ANR来源
     */
    fun addCallerInfo(key: String, info: String) {
        callerInfo[key] = "[$key] $info (${SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date())})"
    }
    
    /**
     * 检查主线程健康状态
     */
    private fun checkMainThreadHealth() {
        synchronized(sampleLock) { sampleHeartbeat() }
    }

    private fun sampleHeartbeat() {
        val elapsed = synchronized(mainThreadHandler) {
            if (!running.get()) return
            val now = SystemClock.uptimeMillis()
            if (heartbeatSentAt < 0) {
                heartbeatSentAt = now
                heartbeatWarned = false
                heartbeatDumped = false
                mainThreadHandler.post { reportThreadHealthy() }
                return
            }
            val age = now - heartbeatSentAt
            if (age > maxBlockDuration.get() && age > WARNING_THRESHOLD_MS) maxBlockDuration.set(age)
            when {
                age > ANR_THRESHOLD_MS && !heartbeatDumped -> heartbeatDumped = true
                age in (WARNING_THRESHOLD_MS + 1)..ANR_THRESHOLD_MS && !heartbeatWarned -> heartbeatWarned = true
                else -> return
            }
            age
        }
        val message = context.getString(R.string.anr_main_thread_not_responding, elapsed)
        if (elapsed > ANR_THRESHOLD_MS) {
            anrCount.incrementAndGet()
            AppLogger.e(tag, "$message - 可能发生ANR!")
            captureFullThreadDump()
        } else {
            warningCount.incrementAndGet()
            AppLogger.w(tag, "$message - 警告")
        }
    }
    
    /**
     * 获取主线程实例的引用
     */
    private fun getMainThread(): Thread? {
        try {
            // 尝试方法1：通过Looper的对应线程
            Looper.getMainLooper().thread?.let { return it }
            
            // 尝试方法2：遍历所有线程查找main线程
            val threadGroup = Thread.currentThread().threadGroup ?: return null
            val threadCount = threadGroup.activeCount()
            val threads = arrayOfNulls<Thread>(threadCount)
            threadGroup.enumerate(threads)
            
            return threads.filterNotNull().find { it.name == MAIN_THREAD_NAME }
        } catch (e: Exception) {
            AppLogger.e(tag, "获取主线程失败", e)
            return null
        }
    }
    
    /**
     * 捕获完整的线程转储信息，包括主线程和其他重要线程
     */
    private fun captureFullThreadDump() {
        try {
            val sbDump = StringBuilder()
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
            
            sbDump.append(context.getString(R.string.anr_thread_dump_header, dateFormat.format(Date())))
            
            // 首先获取主线程信息
            val mainThreadStack: String = mainThread?.let {
                try {
                    val stackTraceElements = it.stackTrace
                    val stackStr = stackTraceElements.joinToString("\n") { element -> "    at $element" }
                    context.getString(R.string.anr_main_thread_with_state, it.name, it.state, stackStr)
                } catch (e: Exception) {
                    context.getString(R.string.anr_cannot_get_main_thread_stack, e.message ?: "")
                }
            } ?: context.getString(R.string.anr_cannot_get_main_thread_ref)
            
            // 添加主线程信息
            sbDump.append(context.getString(R.string.anr_main_thread_section, mainThreadStack))
            
            // 添加主线程分析
            val analysis = analyzeStackTrace(mainThreadStack)
            
            sbDump.append(context.getString(R.string.anr_analysis_section, analysis))

            // 获取并添加调用者信息
            if (callerInfo.isNotEmpty()) {
                sbDump.append(context.getString(R.string.anr_recent_call_info))
                callerInfo.forEach { (_, info) -> sbDump.append("$info\n") }
                sbDump.append("\n")
            }
            
            // 保存线程转储
            val timestamp = System.currentTimeMillis()
            val trace = Pair(timestamp, sbDump.toString())
            
            // 更新堆栈跟踪历史
            stackTraces.add(trace)
            if (stackTraces.size > MAX_STACK_TRACES) {
                stackTraces.removeAt(0)
            }
            
            // 输出到日志
            AppLogger.e(tag, "检测到ANR! 完整线程转储:\n${sbDump}")
            
        } catch (e: Exception) {
            AppLogger.e(tag, "捕获线程转储失败", e)
        }
    }
    
    /**
     * 分析堆栈跟踪，提取并列出堆栈中的包名（仅保留com.ai.assistance.operit包）
     */
    private fun analyzeStackTrace(stackTrace: String): String {
        val analysis = StringBuilder()
        val targetPackage = "com.ai.assistance.operit"
        val lines = mutableListOf<String>()
        
        for (line in stackTrace.lines()) {
            // 匹配堆栈行格式: at package.Class.method(File.java:line)
            val atIndex = line.indexOf("at ")
            if (atIndex >= 0) {
                val stackPart = line.substring(atIndex + 3).trim()
                // 只保留com.ai.assistance.operit包的堆栈
                if (stackPart.startsWith(targetPackage)) {
                    lines.add(line.trim())
                }
            }
        }
        
        // 输出捕捉到的堆栈行
        if (lines.isNotEmpty()) {
            analysis.append(context.getString(R.string.anr_package_calls, targetPackage, lines.size))
            lines.forEach { line ->
                analysis.append("$line\n")
            }
        } else {
            analysis.append(context.getString(R.string.anr_cannot_extract_package_info, targetPackage))
        }
        
        return analysis.toString()
    }
    
    /**
     * 保存ANR报告到文件
     */
    private data class Report(val anrs: Int, val warnings: Int, val maxBlockMs: Long, val stacks: List<Pair<Long, String>>)

    private fun saveAnrReport(report: Report): Boolean {
        var incomplete: File? = null
        try {
            val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
            val timestamp = dateFormat.format(Date())
            val dir = context.getExternalFilesDir("anr_reports") ?: return false
            dir.mkdirs()
            val file = File.createTempFile("anr_report_${timestamp}_", ".txt", dir)
            incomplete = file
            
            FileOutputStream(file).use { fos ->
                OutputStreamWriter(fos).use { writer ->
                    writer.write(context.getString(R.string.anr_report_header))
                    writer.write(context.getString(R.string.anr_report_time, SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())))
                    writer.write(context.getString(R.string.anr_report_anr_count, report.anrs))
                    writer.write(context.getString(R.string.anr_report_warning_count, report.warnings))
                    writer.write(context.getString(R.string.anr_report_max_block, report.maxBlockMs))

                    writer.write(context.getString(R.string.anr_system_info_header))
                    writer.write(context.getString(R.string.anr_android_version, android.os.Build.VERSION.SDK_INT))
                    writer.write(context.getString(R.string.anr_device, android.os.Build.MANUFACTURER, android.os.Build.MODEL))
                    writer.write(context.getString(R.string.anr_memory_info))
                    val rt = Runtime.getRuntime()
                    writer.write(context.getString(R.string.anr_max_memory, rt.maxMemory() / 1024 / 1024))
                    writer.write(context.getString(R.string.anr_allocated_memory, rt.totalMemory() / 1024 / 1024))
                    writer.write(context.getString(R.string.anr_free_memory, rt.freeMemory() / 1024 / 1024))

                    writer.write(context.getString(R.string.anr_stack_trace_history_header))
                    report.stacks.forEach { (time, stack) ->
                        val timeStr = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date(time))
                        writer.write(context.getString(R.string.anr_time, timeStr))
                        writer.write("$stack\n\n")
                    }

                    writer.write(context.getString(R.string.anr_caller_info_header))
                    callerInfo.forEach { (_, info) -> 
                        writer.write("$info\n") 
                    }
                }
            }
            
            incomplete = null
            AppLogger.i(tag, "ANR报告已保存到: ${file.absolutePath}")
            return true
        } catch (e: Exception) {
            runCatching { incomplete?.delete() }
            AppLogger.e(tag, "保存ANR报告失败", e)
            return false
        }
    }
}
