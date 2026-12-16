package com.ai.assistance.operit.data.mcp

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.mcp.MCPManager
import com.ai.assistance.operit.core.tools.mcp.MCPPackage
import com.ai.assistance.operit.core.tools.mcp.MCPServerConfig
import com.ai.assistance.operit.core.tools.mcp.MCPToolExecutor
import com.ai.assistance.operit.data.mcp.plugins.MCPBridge
import com.ai.assistance.operit.data.mcp.plugins.MCPBridgeClient
import com.ai.assistance.operit.data.mcp.plugins.MCPConfigGenerator
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.preferences.LegacyStoragePreferences
import com.ai.assistance.operit.util.OperitManagedPaths

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 统一的MCP仓库管理类
 * 
 * 职责：
 * - 管理MCP服务器的UI状态和数据
 * - 处理插件的安装、卸载
 * - 管理已安装插件的状态跟踪
 * - 处理远程服务器的添加和管理
 * 
 * 配置管理由MCPLocalServer单独处理
 *
 * 插件包存储（Phase 4 迁移）：
 * - 新安装只写入 [OperitManagedPaths.internalMcpPackages]
 *   （`filesDir/operit/mcp/packages/<pluginId>`）。
 * - 读取时内部优先，旧版 `Download/Operit/mcp_plugins/<pluginId>` 仅在 legacy MCP
 *   读取开关开启时作为只读兼容源（见 [resolvePluginPackageDir]）。
 */
class MCPRepository private constructor(private val context: Context) {
    // Lazily resolved so getting the singleton on the main thread (e.g. cold-start route restore)
    // never triggers MCPLocalServer's synchronous disk/DataStore init; the IO collector below
    // resolves it off the main thread.
    private val mcpLocalServer: MCPLocalServer by lazy { MCPLocalServer.getInstance(context) }

    private val paths = OperitManagedPaths(context)
    private val legacyPrefs: LegacyStoragePreferences by lazy { LegacyStoragePreferences.getInstance(context) }
    private val scanLock = Any()

    companion object {
        private const val TAG = "MCPRepository"
        private const val BUFFER_SIZE = 8192
        private const val CONNECT_TIMEOUT = 10000
        private const val READ_TIMEOUT = 15000
        private val legacyReadSwitchMutex = Mutex()

        @Volatile private var instance: MCPRepository? = null

        fun getInstance(context: Context): MCPRepository =
            instance ?: synchronized(this) {
                instance ?: MCPRepository(context.applicationContext).also { instance = it }
            }
    }

    // UI状态管理
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _mcpServers = MutableStateFlow<List<MCPLocalServer.PluginMetadata>>(emptyList())
    val mcpServers: StateFlow<List<MCPLocalServer.PluginMetadata>> = _mcpServers.asStateFlow()

    // 已安装插件ID管理
    private val _installedPluginIds = MutableStateFlow<Set<String>>(emptySet())
    val installedPluginIds: StateFlow<Set<String>> = _installedPluginIds.asStateFlow()

    // ==================== 插件包目录解析 ====================

    /**
     * 解析插件包目录：先查内部主目录 `filesDir/operit/mcp/packages/<pluginId>`，
     * 再（仅当 legacy MCP 读取开关开启时）查旧版 `Download/Operit/mcp_plugins/<pluginId>`。
     * 只返回已存在的目录，绝不创建任何路径。新安装只写内部目录。
     */
    fun resolvePluginPackageDir(pluginId: String): File? {
        val internal = resolveMcpPackageDirectory(paths.internalMcpPackages, pluginId)
            ?: return null
        if (internal.exists() && internal.isDirectory) return internal
        if (runBlocking { legacyPrefs.isReadLegacyMcp() }) {
            val legacy = resolveMcpPackageDirectory(paths.legacyMcp, pluginId)
                ?: return null
            if (legacy.exists() && legacy.isDirectory) return legacy
        }
        return null
    }

    init {
        // 在后台监听 MCPLocalServer 的配置变化；StateFlow 会立即重放当前值完成首次扫描，
        // 避免在单例构造/主线程上同步做磁盘扫描与 runBlocking。
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            mcpLocalServer.pluginMetadata.collect {
                // 当插件元数据发生变化时，重新加载插件列表
                loadPluginsFromMCPLocalServer()
            }
        }
    }

    fun refreshInstalledPlugins() {
        loadPluginsFromMCPLocalServer()
    }

    // ==================== 插件状态管理 ====================

    /**
     * 从MCPLocalServer加载插件信息（主要数据源）
     */
    private fun loadPluginsFromMCPLocalServer() {
        synchronized(scanLock) {
        try {
            val pluginMetadata = mcpLocalServer.getAllPluginMetadata()

            // 构建插件列表
            val servers = mutableListOf<MCPLocalServer.PluginMetadata>()
            val installedIds = mutableSetOf<String>()

            pluginMetadata.values.forEach { metadata ->
                // 统一检查：根据 command 判断是否需要物理安装
                val isInstalled = if (metadata.type == "remote") {
                    true // 远程服务器
                } else {
                    isPluginPhysicallyInstalled(metadata.id) // 自动处理 npx/uvx/uv
                }

                if (isInstalled) {
                    installedIds.add(metadata.id)
                }

                // 创建更新的metadata，确保isInstalled字段正确
                val updatedMetadata = metadata.copy(isInstalled = isInstalled)
                servers.add(updatedMetadata)
            }

            // 补充扫描 mcp_plugins 目录中的本地插件（即使它们尚未写入 JSON 配置）
            val physicallyInstalledIds = scanPhysicallyInstalledPlugins()
            installedIds.addAll(physicallyInstalledIds)

            val missingMetadataPluginIds = physicallyInstalledIds - pluginMetadata.keys
            if (missingMetadataPluginIds.isNotEmpty()) {
                AppLogger.d(
                    TAG,
                    "发现 ${missingMetadataPluginIds.size} 个仅存在于 mcp_plugins 的插件: ${missingMetadataPluginIds.joinToString()}"
                )
            }

            missingMetadataPluginIds.forEach { pluginId ->
                servers.add(
                    MCPLocalServer.PluginMetadata(
                        id = pluginId,
                        name = pluginId,
                        description = context.getString(R.string.local_installed_plugin),
                        author = context.getString(R.string.local_installation),
                        isInstalled = true,
                        version = context.getString(R.string.local_version),
                        longDescription = context.getString(R.string.local_installed_plugin),
                        type = "local"
                    )
                )
            }

            _mcpServers.value = servers.sortedBy { it.name }
            _installedPluginIds.value = installedIds

        } catch (e: Exception) {
            AppLogger.e(TAG, "从MCPLocalServer加载插件失败", e)
        }
        }
    }

    /**
     * 扫描文件系统中实际安装的插件（辅助验证）：内部 packages 目录 + 旧版目录（开关开启时）
     */
    private fun scanPhysicallyInstalledPlugins(): Set<String> {
        val installedIds = mutableSetOf<String>()
        try {
            val internalDir = paths.internalMcpPackages
            if (internalDir.exists() && internalDir.isDirectory) {
                internalDir.listFiles()?.forEach { pluginDir ->
                    if (pluginDir.isDirectory && isPluginPhysicallyInstalled(pluginDir.name)) {
                        installedIds.add(pluginDir.name)
                    }
                }
            }
            if (runBlocking { legacyPrefs.isReadLegacyMcp() }) {
                val legacyDir = paths.legacyMcp
                if (legacyDir.exists() && legacyDir.isDirectory) {
                    legacyDir.listFiles()?.forEach { pluginDir ->
                        if (pluginDir.isDirectory && isPluginPhysicallyInstalled(pluginDir.name)) {
                            installedIds.add(pluginDir.name)
                        }
                    }
                }
            }
            AppLogger.d(TAG, "文件系统扫描到已安装插件: ${installedIds.size}")
        } catch (e: Exception) {
            AppLogger.e(TAG, "扫描文件系统插件失败", e)
        }
        return installedIds
    }

    /**
     * 判断插件是否需要物理安装（npx/uvx/uv/remote 类型不需要）
     */
    private fun needsPhysicalInstallation(serverId: String): Boolean {
        val serverConfig = mcpLocalServer.getMCPServer(serverId)
        val command = serverConfig?.command?.lowercase() ?: return true
        
        return commandNeedsPhysicalInstallation(command)
    }
    
    /**
     * 判断命令类型是否需要物理安装
     * @param command 命令字符串（小写）
     * @return true 如果需要物理安装，false 如果是 npx/uvx/uv 等不需要物理安装的命令
     */
    private fun commandNeedsPhysicalInstallation(command: String): Boolean {
        // npx、uvx、uv、remote 类型的插件不需要物理安装
        return when (command) {
            "npx" -> false
            "uvx" -> false
            "uv" -> false
            else -> true
        }
    }
    
    /**
     * 检查 JSON 配置中的所有服务器是否需要物理安装
     * @param jsonConfig JSON 配置字符串
     * @return true 如果至少有一个服务器需要物理安装，false 如果所有服务器都不需要物理安装
     */
    fun checkConfigNeedsPhysicalInstallation(jsonConfig: String): Boolean {
        try {
            val jsonElement = Json.parseToJsonElement(jsonConfig)
            val mcpServersObject = jsonElement.jsonObject["mcpServers"]?.jsonObject
            
            if (mcpServersObject == null) {
                AppLogger.w(TAG, "No mcpServers found in config, assuming needs installation")
                return true
            }
            
            // 检查每个服务器的 command
            for ((serverId, serverConfigElement) in mcpServersObject) {
                val serverConfig = serverConfigElement.jsonObject
                val command = serverConfig["command"]?.toString()?.trim('"')?.lowercase() ?: return true
                
                if (commandNeedsPhysicalInstallation(command)) {
                    AppLogger.d(TAG, "Server $serverId with command '$command' requires physical installation")
                    return true
                }
            }
            
            // 所有命令都是 npx/uvx/uv，不需要物理安装
            AppLogger.d(TAG, "All commands in config are npx/uvx/uv, no physical installation needed")
            return false
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error checking if config needs physical installation", e)
            return true
        }
    }

    /**
     * 检查插件是否在文件系统中物理存在（内部优先，旧版仅开关开启时视为存在）
     */
    private fun isPluginPhysicallyInstalled(serverId: String): Boolean {
        // 如果不需要物理安装，直接返回 true
        if (!needsPhysicalInstallation(serverId)) {
            return true
        }
        
        val pluginDir = resolvePluginPackageDir(serverId) ?: return false
        val hasContent = pluginDir.listFiles()?.isNotEmpty() ?: false
        return if (hasContent) checkForRequiredFiles(pluginDir) else false
    }

    /**
     * 检查插件是否已安装（优先从MCPLocalServer检查）
     */
    fun isPluginInstalled(serverId: String): Boolean {
        val metadata = mcpLocalServer.getPluginMetadata(serverId)
        return if (metadata == null) {
            false // 没有元数据记录
        } else if (metadata.type == "remote") {
            true // 远程服务器配置后即为已安装
        } else {
            isPluginPhysicallyInstalled(serverId) // 自动处理 npx/uvx/uv
        }
    }

    /**
     * 获取已安装插件的路径（内部优先，旧版仅开关开启时）
     */
    fun getInstalledPluginPath(serverId: String): String? {
        // 对于 npx/uvx/uv 类型的插件，返回一个虚拟路径标记
        if (!needsPhysicalInstallation(serverId)) {
            return "virtual://$serverId"
        }
        
        val pluginDir = resolvePluginPackageDir(serverId) ?: return null

        val subdirs = pluginDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        return if (subdirs.isNotEmpty()) {
            val repoDir = subdirs.find { it.name.contains(serverId, ignoreCase = true) }
            repoDir?.path ?: subdirs.first().path
                                } else {
            if (pluginDir.listFiles()?.isNotEmpty() == true) pluginDir.path else null
        }
    }

    // ==================== 插件安装功能 ====================

    /**
     * 安装MCP插件
     */
    suspend fun installMCPServer(
        pluginId: String,
        progressCallback: (InstallProgress) -> Unit = {}
    ): InstallResult {
        return withContext(Dispatchers.IO) {
            val metadata = _mcpServers.value.find { it.id == pluginId }
            if (metadata == null) {
                AppLogger.e(TAG, "找不到服务器信息: $pluginId")
                return@withContext InstallResult.Error(context.getString(R.string.mcp_repository_server_not_found))
            }

            val result = installPluginInternal(metadata, progressCallback)
            
            if (result is InstallResult.Success) {
                // 保存插件元数据到MCPLocalServer
                savePluginMetadata(metadata, result.pluginPath)
                // 重新加载插件状态
                loadPluginsFromMCPLocalServer()
            }

            result
        }
    }

    /**
     * 安装MCP插件 - 使用服务器对象
     */
    suspend fun installMCPServerWithObject(
        server: MCPLocalServer.PluginMetadata,
        progressCallback: (InstallProgress) -> Unit = {}
    ): InstallResult {
        return withContext(Dispatchers.IO) {
            AppLogger.d(TAG, "安装服务器插件: ${server.name} (ID: ${server.id})")

            val result = installPluginInternal(server, progressCallback)
            
            if (result is InstallResult.Success) {
                // 保存插件元数据到MCPLocalServer
                savePluginMetadata(server, result.pluginPath)
                // 重新加载插件状态
                loadPluginsFromMCPLocalServer()
            }

            result
        }
    }

    /**
     * 从本地ZIP文件安装MCP插件
     */
    suspend fun installMCPServerFromZip(
            serverId: String,
        zipUri: Uri,
            name: String,
            description: String,
            author: String,
            progressCallback: (InstallProgress) -> Unit = {}
    ): InstallResult {
        return withContext(Dispatchers.IO) {
            _isLoading.value = true
            _errorMessage.value = null

            try {
                AppLogger.d(TAG, "从本地ZIP安装插件, ID: $serverId, Name: $name")

                val server = MCPLocalServer.PluginMetadata(
                                id = serverId,
                                name = name,
                                description = description,
                                logoUrl = "",
                                author = author,
                                isInstalled = false,
                                version = "1.0.0",
                                updatedAt = "",
                                longDescription = description,
                                repoUrl = "",
                                type = "local"
                        )

                val result = installPluginFromZipInternal(server, zipUri, progressCallback)

                if (result is InstallResult.Success) {
                    savePluginMetadata(server, result.pluginPath)
                    // 重新加载插件状态
                    loadPluginsFromMCPLocalServer()
                }

                result
            } catch (e: Exception) {
                AppLogger.e(TAG, "从本地ZIP安装插件失败", e)
                InstallResult.Error(context.getString(R.string.mcp_repository_install_error, e.message ?: ""))
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * 卸载MCP插件
     */
    suspend fun uninstallMCPServer(pluginId: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                if (!isSafeMcpPluginId(pluginId)) {
                    AppLogger.e(TAG, "拒绝卸载非法插件 ID: $pluginId")
                    return@withContext false
                }
                val runtimeShutdownPlan = buildMcpRuntimeShutdownPlan(pluginId)
                // 删除插件包目录：内部优先，旧版目录仅在开关开启时解析（用户显式卸载
                // 是删除该插件自身文件的唯一合法入口；旧版配置 mcp_config.json 永不修改）。
                val pluginDir = resolvePluginPackageDir(pluginId)
                val result = if (pluginDir != null) {
                    pluginDir.deleteRecursively()
                } else {
                    true // 目录不存在，认为卸载成功
                }

                if (result) {
                    stopAndUnregisterMcpRuntime(runtimeShutdownPlan, unregisterBridge = true)
                    // 从MCPLocalServer中移除配置
                    mcpLocalServer.removeMCPServer(pluginId)
                    // 重新加载插件状态
                    loadPluginsFromMCPLocalServer()
                    AppLogger.d(TAG, "插件卸载成功: $pluginId")
                } else {
                    AppLogger.e(TAG, "插件卸载失败: $pluginId")
                }

                result
            } catch (e: Exception) {
                AppLogger.e(TAG, "卸载插件时发生错误: $pluginId", e)
                false
            }
        }
    }

    // ==================== 内部安装实现 ====================

    /**
     * 内部安装插件实现
     */
    private suspend fun installPluginInternal(
        server: MCPLocalServer.PluginMetadata,
        progressCallback: (InstallProgress) -> Unit
    ): InstallResult {
        progressCallback(InstallProgress.Preparing)

        try {
            AppLogger.d(TAG, "安装插件 - 名称: ${server.name}, URL: ${server.repoUrl}")

            val pluginDir = resolveMcpPackageDirectory(paths.internalMcpPackages, server.id)
                ?: return InstallResult.Error(
                    context.getString(R.string.mcp_repository_invalid_plugin_id)
                )
            if (pluginDir.exists()) {
                AppLogger.d(TAG, "删除已存在的插件目录: ${pluginDir.path}")
                pluginDir.deleteRecursively()
            }
            pluginDir.mkdirs()

            val repoOwnerAndName = extractOwnerAndRepo(server.repoUrl)
            if (repoOwnerAndName == null) {
                AppLogger.e(TAG, "无法从 URL 提取仓库信息: ${server.repoUrl}")
                return InstallResult.Error(context.getString(R.string.mcp_repository_invalid_github_url))
            }

            val (owner, repoName) = repoOwnerAndName
            AppLogger.d(TAG, "准备下载仓库: $owner/$repoName")

            progressCallback(InstallProgress.Downloading(0))
            val zipFile = downloadRepositoryZip(owner, repoName, server.id, progressCallback)

            if (zipFile == null || !zipFile.exists()) {
                return InstallResult.Error(context.getString(R.string.mcp_repository_download_zip_failed))
            }

            progressCallback(InstallProgress.Extracting(0))
            val extractSuccess = extractZipFile(zipFile, pluginDir, progressCallback)
            zipFile.delete()

            if (!extractSuccess) {
                pluginDir.deleteRecursively()
                return InstallResult.Error(context.getString(R.string.mcp_repository_extract_repo_failed))
            }

            val extractedDirs = pluginDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
            if (extractedDirs.isEmpty()) {
                return InstallResult.Error(context.getString(R.string.mcp_repository_no_repo_dir))
            }

            val mainDir = extractedDirs.first()
            AppLogger.d(TAG, "插件解压成功，主目录: ${mainDir.path}")

            progressCallback(InstallProgress.Finished)
            return InstallResult.Success(mainDir.path)

        } catch (e: Exception) {
            AppLogger.e(TAG, "安装插件失败", e)
            return InstallResult.Error(context.getString(R.string.mcp_repository_plugin_install_error, e.message ?: ""))
        }
    }

    /**
     * 从ZIP文件安装插件的内部实现
     */
    private suspend fun installPluginFromZipInternal(
        server: MCPLocalServer.PluginMetadata,
        zipUri: Uri,
        progressCallback: (InstallProgress) -> Unit
    ): InstallResult {
        progressCallback(InstallProgress.Preparing)

        try {
            AppLogger.d(TAG, "从本地ZIP安装插件 - 名称: ${server.name}, URI: $zipUri")

            val pluginDir = resolveMcpPackageDirectory(paths.internalMcpPackages, server.id)
                ?: return InstallResult.Error(
                    context.getString(R.string.mcp_repository_invalid_plugin_id)
                )
            if (pluginDir.exists()) {
                AppLogger.d(TAG, "删除已存在的插件目录: ${pluginDir.path}")
                pluginDir.deleteRecursively()
            }
            pluginDir.mkdirs()

            val tempFile = safeMcpTempFile(context.cacheDir, server.id, "local")
                ?: return InstallResult.Error(
                    context.getString(R.string.mcp_repository_invalid_plugin_id)
                )
            if (tempFile.exists()) tempFile.delete()

            progressCallback(InstallProgress.Downloading(0))

            // 从URI读取ZIP文件
            context.contentResolver.openInputStream(zipUri)?.use { inputStream ->
                tempFile.outputStream().use { outputStream ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var bytesRead: Int
                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        outputStream.write(buffer, 0, bytesRead)
                        progressCallback(InstallProgress.Downloading(-1))
                    }
                }
            } ?: return InstallResult.Error(context.getString(R.string.mcp_repository_cannot_read_zip))

            progressCallback(InstallProgress.Extracting(0))
            val extractSuccess = extractZipFile(tempFile, pluginDir, progressCallback)
            tempFile.delete()

            if (!extractSuccess) {
                pluginDir.deleteRecursively()
                return InstallResult.Error(context.getString(R.string.mcp_repository_extract_local_zip_failed))
            }

            val extractedDirs = pluginDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
            val mainDir = if (extractedDirs.isEmpty()) pluginDir else extractedDirs.first()
            
            AppLogger.d(TAG, "本地插件解压成功，主目录: ${mainDir.path}")

            progressCallback(InstallProgress.Finished)
            return InstallResult.Success(mainDir.path)

        } catch (e: Exception) {
            AppLogger.e(TAG, "安装本地ZIP插件失败", e)
            return InstallResult.Error(context.getString(R.string.mcp_repository_install_local_zip_error, e.message ?: ""))
        }
    }

    // ==================== 下载和解压工具方法 ====================

    /**
     * 下载仓库ZIP文件
     */
    private suspend fun downloadRepositoryZip(
        owner: String,
        repoName: String,
        serverId: String,
        progressCallback: (InstallProgress) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val defaultBranch = getGithubDefaultBranch(owner, repoName)

        if (defaultBranch == null) {
            AppLogger.e(TAG, "无法确定 $owner/$repoName 的默认分支，下载失败")
            return@withContext null
        }
        
        val zipUrl = "https://github.com/$owner/$repoName/archive/refs/heads/$defaultBranch.zip"
        AppLogger.d(TAG, "从确定的默认分支 '$defaultBranch' 下载: $zipUrl")
            
            val file = downloadFromUrl(zipUrl, serverId, progressCallback)
            if (file != null && file.exists() && file.length() > 0) {
            AppLogger.d(TAG, "从默认分支 '$defaultBranch' 下载成功")
                return@withContext file
            }
        
        AppLogger.e(TAG, "从默认分支 '$defaultBranch' 下载失败")
        null
    }

    /**
     * 使用 GitHub API 获取仓库的默认分支
     */
    private suspend fun getGithubDefaultBranch(owner: String, repoName: String): String? = withContext(Dispatchers.IO) {
        val apiUrl = "https://api.github.com/repos/$owner/$repoName"
        AppLogger.d(TAG, "从 GitHub API 获取仓库信息: $apiUrl")
        try {
            val url = URL(apiUrl)
            val connection = com.ai.assistance.operit.features.orbit.proxy.OrbitNet.openConnection(url) as HttpURLConnection
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
            connection.connectTimeout = CONNECT_TIMEOUT
            connection.readTimeout = READ_TIMEOUT

            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                val reader = connection.inputStream.bufferedReader()
                val response = reader.readText()
                reader.close()

                val jsonObject = JsonParser.parseString(response).asJsonObject
                val defaultBranch = jsonObject.get("default_branch")?.asString

                if (!defaultBranch.isNullOrBlank()) {
                    AppLogger.d(TAG, "找到 $owner/$repoName 的默认分支: $defaultBranch")
                    return@withContext defaultBranch
                } else {
                    AppLogger.e(TAG, "在 $owner/$repoName 的 API 响应中找不到 'default_branch'")
                }
            } else {
                AppLogger.e(TAG, "GitHub API 请求失败，响应码: ${connection.responseCode}，URL: $apiUrl")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "获取 $owner/$repoName 的默认分支时出错", e)
        }
        null
    }

    /**
     * 从URL下载文件
     */
    private suspend fun downloadFromUrl(
        zipUrl: String,
        serverId: String,
        progressCallback: (InstallProgress) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val tempFile = safeMcpTempFile(context.cacheDir, serverId, "repo")
            ?: return@withContext null
        
        try {
            val url = URL(zipUrl)
            val connection = com.ai.assistance.operit.features.orbit.proxy.OrbitNet.openConnection(url) as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT
            connection.readTimeout = READ_TIMEOUT
            connection.doInput = true
            connection.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            )
            
            connection.connect()
            
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                AppLogger.e(TAG, "下载失败，HTTP响应码: ${connection.responseCode}")
                return@withContext null
            }
            
            val contentLength = connection.contentLength.toLong()
            AppLogger.d(TAG, "开始下载，文件大小: $contentLength 字节")
            
            val inputStream = BufferedInputStream(connection.inputStream)
            val outputStream = FileOutputStream(tempFile)
            
            val buffer = ByteArray(BUFFER_SIZE)
            var bytesRead: Int
            var totalBytesRead: Long = 0
            var lastReportedProgress = -1
            
            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                outputStream.write(buffer, 0, bytesRead)
                totalBytesRead += bytesRead
                
                val progress = if (contentLength > 0) {
                    (totalBytesRead * 100 / contentLength).toInt()
                } else -1
                
                if (progress != lastReportedProgress) {
                    progressCallback(InstallProgress.Downloading(progress))
                    lastReportedProgress = progress
                }
            }
            
            outputStream.flush()
            outputStream.close()
            inputStream.close()
            
            AppLogger.d(TAG, "下载完成，保存到: ${tempFile.path}")
            return@withContext tempFile
            
        } catch (e: Exception) {
            AppLogger.e(TAG, "下载ZIP文件失败: ${e.message}", e)
            if (tempFile.exists()) tempFile.delete()
            return@withContext null
        }
    }

    /**
     * 解压ZIP文件
     */
    private suspend fun extractZipFile(
        zipFile: File,
        targetDir: File,
        progressCallback: (InstallProgress) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            targetDir.mkdirs()
            AppLogger.d(TAG, "开始从${zipFile.path}提取文件到${targetDir.path}")
            
            ZipFile(zipFile).use { zip ->
                val inputStream = zipFile.inputStream()
                val zipInputStream = ZipInputStream(BufferedInputStream(inputStream))
                
                var entry = zipInputStream.nextEntry
                val totalEntries = countZipEntries(zipFile)
                var extractedCount = 0
                var lastReportedProgress = -1
                
                while (entry != null) {
                    val entryName = entry.name
                    
                    if (entryName.contains("__MACOSX") || entryName.endsWith(".DS_Store")) {
                        zipInputStream.closeEntry()
                        entry = zipInputStream.nextEntry
                        continue
                    }
                    
                    val outFile = resolveMcpZipEntryTarget(targetDir, entryName)
                        ?: throw SecurityException("ZIP entry escapes MCP package root: $entryName")
                    
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        
                        val outputStream = FileOutputStream(outFile)
                        val buffer = ByteArray(BUFFER_SIZE)
                        var len: Int
                        
                        while (zipInputStream.read(buffer).also { len = it } > 0) {
                            outputStream.write(buffer, 0, len)
                        }
                        
                        outputStream.close()
                    }
                    
                    zipInputStream.closeEntry()
                    entry = zipInputStream.nextEntry
                    
                    extractedCount++
                    val progress = if (totalEntries > 0) {
                        (extractedCount * 100 / totalEntries).toInt()
                    } else -1
                    
                    if (progress != lastReportedProgress) {
                        progressCallback(InstallProgress.Extracting(progress))
                        lastReportedProgress = progress
                    }
                }
                
                zipInputStream.close()
                inputStream.close()
            }
            
            AppLogger.d(TAG, "解压完成，文件解压到: ${targetDir.path}")
            return@withContext true
            
        } catch (e: Exception) {
            AppLogger.e(TAG, "解压ZIP文件失败", e)
            return@withContext false
        }
    }

    // ==================== 工具方法 ====================

    /**
     * 计算ZIP文件中的条目数量
     */
    private fun countZipEntries(zipFile: File): Int {
        var count = 0
        try {
            val inputStream = zipFile.inputStream()
            val zipInputStream = ZipInputStream(BufferedInputStream(inputStream))
            
            while (zipInputStream.nextEntry != null) {
                count++
                zipInputStream.closeEntry()
            }
            
            zipInputStream.close()
            inputStream.close()
        } catch (e: Exception) {
            AppLogger.e(TAG, "计算ZIP条目数量失败", e)
        }
        return count
    }

    /**
     * 从GitHub仓库URL中提取所有者和仓库名
     */
    @SuppressLint("SuspiciousIndentation")
    private fun extractOwnerAndRepo(repoUrl: String): Pair<String, String>? {
        val regex = "(?:https?://)?(?:www\\.)?github\\.com/([\\w.-]+)/([\\w.-]+)(?:\\.git)?/?.*".toRegex()
        val matchResult = regex.find(repoUrl)
        
        if (matchResult != null && matchResult.groupValues.size >= 3) {
        val owner = matchResult.groupValues[1]
        val repo = matchResult.groupValues[2]
        
            if (owner.isNotBlank() && repo.isNotBlank()) {
                return owner to repo
            }
        }
        
        return null
    }

    /**
     * 检查插件目录中是否包含必要的关键文件
     */
    private fun checkForRequiredFiles(pluginDir: File): Boolean {
        val subdirs = pluginDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        
        return if (subdirs.isNotEmpty()) {
            hasPluginRequiredFiles(subdirs.first())
        } else {
            hasPluginRequiredFiles(pluginDir)
        }
    }

    /**
     * 检查目录是否包含插件所需的必要文件
     */
    private fun hasPluginRequiredFiles(dir: File): Boolean {
        val requiredFiles = listOf(
            "mcp.config.json", "README.md", "package.json",
            "index.js", "index.py", "main.py", "main.js"
        )
        
        val dirFiles = dir.listFiles() ?: return false
        
        val hasAnyRequiredFile = requiredFiles.any { requiredFile ->
            dirFiles.any { it.name.equals(requiredFile, ignoreCase = true) }
        }
        
        if (!hasAnyRequiredFile) {
            val subDirs = dirFiles.filter { it.isDirectory }
            if (subDirs.isNotEmpty()) {
                return subDirs.any { hasPluginRequiredFiles(it) }
            }
        }
        
        return hasAnyRequiredFile
    }

    /**
     * 保存插件元数据到MCPLocalServer
     */
    private suspend fun savePluginMetadata(server: MCPLocalServer.PluginMetadata, pluginPath: String) {
        val metadata = server.copy(
            type = "local",
            installedPath = pluginPath,
            installedTime = System.currentTimeMillis()
        )
        
        mcpLocalServer.addOrUpdatePluginMetadata(metadata)
    }
    // ==================== 远程服务器管理 ====================

    /**
     * 添加远程服务器
     */
    suspend fun addRemoteServer(server: MCPLocalServer.PluginMetadata) {
        withContext(Dispatchers.IO) {
            if (server.type != "remote" || server.endpoint == null) {
                AppLogger.e(TAG, "addRemoteServer调用了无效的远程服务器: ${server.id}")
                return@withContext
            }

            // For remote servers, we no longer create a local process.
            // We just store the metadata. The bridge will handle the connection.

            // 保存远程服务器元数据
            val metadata = server.copy(
                type = "remote",
                installedTime = System.currentTimeMillis()
            )
            
            AppLogger.d(TAG, "添加远程服务器: ${server.id}, bearerToken: ${if (server.bearerToken.isNullOrEmpty()) "absent" else "present (redacted)"}, headers: ${server.headers?.keys}")
            
            mcpLocalServer.addOrUpdatePluginMetadata(metadata)

            // 重新加载插件状态
            loadPluginsFromMCPLocalServer()
        }
    }

    /**
     * 更新远程服务器
     */
    suspend fun updateRemoteServer(server: MCPLocalServer.PluginMetadata) {
        withContext(Dispatchers.IO) {
            val metadata = mcpLocalServer.getPluginMetadata(server.id)
            if (metadata == null) {
                AppLogger.e(TAG, "无法找到要更新的插件元数据: ${server.id}")
                return@withContext
            }

            // 更新元数据
            val updatedMetadata = metadata.copy(
                name = server.name,
                description = server.description,
                longDescription = server.longDescription,
                author = server.author,
                endpoint = if (server.type == "remote") server.endpoint else metadata.endpoint,
                connectionType = if (server.type == "remote") server.connectionType else metadata.connectionType,
                bearerToken = if (server.type == "remote") server.bearerToken else metadata.bearerToken,
                headers = if (server.type == "remote") server.headers else metadata.headers
            )
            mcpLocalServer.addOrUpdatePluginMetadata(updatedMetadata)

            // For remote servers, we don't need to update MCPServer config in the same way,
            // as the bridge handles connection details directly from metadata.
            // If any specific server config were needed, it would be updated here.

            // 重新加载插件状态以更新UI
            loadPluginsFromMCPLocalServer()
        }
    }

    /**
     * 删除远程服务器
     */
    suspend fun removeRemoteServer(serverId: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val runtimeShutdownPlan = buildMcpRuntimeShutdownPlan(serverId)
                mcpLocalServer.removeMCPServer(serverId)
                stopAndUnregisterMcpRuntime(runtimeShutdownPlan, unregisterBridge = true)
                // 重新加载插件状态
                loadPluginsFromMCPLocalServer()
                AppLogger.d(TAG, "远程服务器 $serverId 删除成功")
                true
            } catch (e: Exception) {
                AppLogger.e(TAG, "删除远程服务器 $serverId 时出错", e)
                false
            }
        }
    }

    // ==================== 状态同步和管理 ====================

    /**
     * 同步桥接器中服务的实时运行状态
     */
    suspend fun syncBridgeStatus() {
        withContext(Dispatchers.IO) {
            AppLogger.d(TAG, "开始从桥接器同步服务状态...")
            try {
                val bridge = com.ai.assistance.operit.data.mcp.plugins.MCPBridge.getInstance(context)
                val listResponse = bridge.listMcpServices()

                if (listResponse?.optBoolean("success", false) == true) {
                    val services = listResponse.optJSONObject("result")?.optJSONArray("services")
                    val activeServices = mutableSetOf<String>()
                    
                    if (services != null) {
                        for (i in 0 until services.length()) {
                            val service = services.optJSONObject(i)
                            val serviceName = service?.optString("name")
                            val isActive = service?.optBoolean("active", false) ?: false

                            if (!serviceName.isNullOrEmpty()) {
                                val now = System.currentTimeMillis()
                                val wasRunning = mcpLocalServer.isServerLikelyRunning(serviceName)
                                if (isActive) {
                                    activeServices.add(serviceName)
                                }
                                if (isActive && !wasRunning) {
                                    mcpLocalServer.updateServerStatus(
                                        serverId = serviceName,
                                        lastStartTime = now,
                                        errorMessage = ""
                                    )
                                } else if (!isActive && wasRunning) {
                                    mcpLocalServer.updateServerStatus(
                                        serverId = serviceName,
                                        lastStopTime = now
                                    )
                                }
                            }
                        }
                    }
                    
                    // 对于已安装但不在活跃列表中的插件，更新停止时间
                    _installedPluginIds.value.forEach { pluginId ->
                        if (!activeServices.contains(pluginId) && mcpLocalServer.isServerLikelyRunning(pluginId)) {
                            mcpLocalServer.updateServerStatus(
                                serverId = pluginId,
                                lastStopTime = System.currentTimeMillis()
                            )
                        }
                    }
                    AppLogger.d(TAG, "桥接器状态同步完成。活跃服务: ${activeServices.joinToString()}")
                } else {
                    AppLogger.w(TAG, "从桥接器获取服务列表失败")
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "同步桥接器状态时出错", e)
            }
        }
    }

    /**
     * 同步已安装状态
     */
    suspend fun syncInstalledStatus() {
        withContext(Dispatchers.IO) {
            try {
                // 重新从MCPLocalServer加载插件信息
                loadPluginsFromMCPLocalServer()
                AppLogger.d(TAG, "同步插件安装状态完成，${_installedPluginIds.value.size} 个已安装插件")
            } catch (e: Exception) {
                AppLogger.e(TAG, "同步安装状态失败", e)
            }
        }
    }
    /**
     * 初始化仓库
     */
    suspend fun initialize() {
        withContext(Dispatchers.IO) {
            // 重新加载插件状态
            loadPluginsFromMCPLocalServer()
        }
    }

    /**
     * 获取已安装插件的信息
     */
    fun getInstalledPluginInfo(pluginId: String): MCPLocalServer.PluginMetadata? {
        return mcpLocalServer.getPluginMetadata(pluginId)
    }

    suspend fun generatePluginDescription(
        pluginId: String,
        pluginName: String
    ): Result<String> {
        return withContext(Dispatchers.IO) {
            try {
                val metadata =
                    mcpLocalServer.getPluginMetadata(pluginId)
                        ?: return@withContext Result.failure(
                            IllegalStateException(context.getString(R.string.mcp_repository_server_not_found))
                        )

                val toolDescriptions = collectToolDescriptionsForDescriptionGeneration(metadata)
                if (toolDescriptions.isEmpty()) {
                    return@withContext Result.failure(
                        IllegalStateException(context.getString(R.string.mcp_regenerate_description_no_tools))
                    )
                }

                val targetPluginName = pluginName.trim().ifBlank { metadata.name }
                val generatedDescription =
                    EnhancedAIService.generatePackageDescription(
                        context = context,
                        pluginName = targetPluginName,
                        toolDescriptions = toolDescriptions
                    ).trim()

                if (generatedDescription.isBlank()) {
                    return@withContext Result.failure(
                        IllegalStateException(context.getString(R.string.mcp_regenerate_description_empty))
                    )
                }

                Result.success(generatedDescription)
            } catch (e: Exception) {
                AppLogger.e(TAG, "重新生成插件描述失败: $pluginId", e)
                Result.failure(e)
            }
        }
    }

    private suspend fun collectToolDescriptionsForDescriptionGeneration(
        metadata: MCPLocalServer.PluginMetadata
    ): List<String> {
        val cachedToolDescriptions =
            mcpLocalServer.getCachedTools(metadata.id)
                .orEmpty()
                .mapNotNull { cachedTool ->
                    val toolName = cachedTool.name.trim()
                    if (toolName.isEmpty()) {
                        null
                    } else {
                        cachedTool.description.trim()
                            .takeIf { it.isNotEmpty() }
                            ?.let { "$toolName: $it" }
                            ?: toolName
                    }
                }
        if (cachedToolDescriptions.isNotEmpty()) {
            return cachedToolDescriptions
        }

        if (!mcpLocalServer.isRuntimeActivationAllowed(metadata.id)) return emptyList()

        val serviceName =
            when (metadata.type) {
                "remote" -> metadata.name.toServiceName(metadata.id)
                else -> {
                    val pluginConfig = mcpLocalServer.getPluginConfig(metadata.id)
                    MCPConfigGenerator().extractServerNameFromConfig(pluginConfig)
                        ?: metadata.id.substringAfterLast('/').lowercase()
                }
            }

        val client = MCPBridgeClient(context, serviceName)
        return runWithMcpRuntimeActivationGuard(
            isAllowed = { mcpLocalServer.isRuntimeActivationAllowed(metadata.id) },
            onRevoked = { client.unspawn() },
        ) { client.getToolDescriptions() }.orEmpty()
    }

    private fun String.toServiceName(pluginId: String): String {
        return trim()
            .replace(" ", "_")
            .lowercase()
            .ifBlank { pluginId.substringAfterLast('/').lowercase() }
    }

    /**
     * 手动刷新插件列表
     * 会重新加载配置文件，自动识别新添加的 mcpServers 配置
     */
    suspend fun refreshPluginList() {
        withContext(Dispatchers.IO) {
            // 重新加载配置文件（会自动识别新的 mcpServers 配置并创建元数据）
            mcpLocalServer.reloadConfigurations()
            // 重新加载插件列表
            loadPluginsFromMCPLocalServer()
            AppLogger.d(TAG, "插件列表已刷新")
        }
    }

    /**
     * 为加载成功的插件注册工具
     * 优先使用本地缓存的工具信息，避免重复连接服务
     *
     * @param successfulPluginIds 加载成功的插件ID列表
     */
    fun registerToolsForLoadedPlugins(successfulPluginIds: List<String>) {
        if (successfulPluginIds.isEmpty()) {
            AppLogger.d(TAG, "没有成功加载的插件，无需注册工具")
            return
        }

        AppLogger.d(TAG, "开始为 ${successfulPluginIds.size} 个插件注册工具: ${successfulPluginIds.joinToString()}")

        val mcpManager = MCPManager.getInstance(context)
        val toolHandler = AIToolHandler.getInstance(context)
        val mcpToolExecutor = MCPToolExecutor(context, mcpManager)

        successfulPluginIds.forEach { pluginId ->
            try {
                if (!mcpLocalServer.isRuntimeActivationAllowed(pluginId)) {
                    AppLogger.d(TAG, "跳过不可用或已禁用的MCP插件注册: $pluginId")
                    return@forEach
                }
                AppLogger.d(TAG, "正在为插件 $pluginId 注册工具...")

                val pluginMetadata = mcpLocalServer.getPluginMetadata(pluginId)
                if (pluginMetadata == null) {
                    AppLogger.w(TAG, "在MCPLocalServer中找不到插件 $pluginId 的元数据")
                    return@forEach
                }

                // 统一注册服务器，无论是缓存还是动态
                val serverConfig = MCPServerConfig(
                    name = pluginId,
                    endpoint = if (pluginMetadata.type == "remote") pluginMetadata.endpoint ?: "" else "mcp://plugin/$pluginId",
                    description = pluginMetadata.description,
                    capabilities = listOf("tools"),
                    extraData = emptyMap()
                )
                mcpManager.registerServer(pluginId, serverConfig)
                if (!mcpLocalServer.isRuntimeActivationAllowed(pluginId)) {
                    unregisterMcpRuntimeEntries(buildMcpRuntimeShutdownPlan(pluginId))
                    return@forEach
                }
                AppLogger.d(TAG, "已在MCPManager中注册服务器: $pluginId (类型: ${pluginMetadata.type})")

                // 获取工具信息
                val toolsToRegister = getToolsForPlugin(pluginId)

                if (!mcpLocalServer.isRuntimeActivationAllowed(pluginId)) {
                    runBlocking { stopAndUnregisterMcpRuntime(buildMcpRuntimeShutdownPlan(pluginId)) }
                    return@forEach
                }

                if (toolsToRegister.isEmpty()) {
                    AppLogger.w(TAG, "插件 $pluginId 没有可注册的工具")
                    return@forEach
                }

                // 统一注册工具
                for (toolInfo in toolsToRegister) {
                    if (!mcpLocalServer.isRuntimeActivationAllowed(pluginId)) break
                    val prefixedToolName = "$pluginId:${toolInfo.name}"

                    if (toolHandler.getToolExecutor(prefixedToolName) != null) {
                        AppLogger.d(TAG, "工具 $prefixedToolName 已注册，跳过")
                        continue
                    }

                    runBlocking {
                        toolHandler.registerTool(
                            name = prefixedToolName,
                            executor = mcpToolExecutor,
                            descriptionGenerator = { tool ->
                                val baseDescription = toolInfo.description
                                val paramsString = if (tool.parameters.isNotEmpty()) {
                                    "\nParameters: " + tool.parameters.joinToString(", ") { "${it.name}='${it.value}'" }
                                } else ""
                                baseDescription + paramsString
                            }
                        )
                    }
                    AppLogger.i(TAG, "成功注册工具: $prefixedToolName")
                }
                if (!mcpLocalServer.isRuntimeActivationAllowed(pluginId)) {
                    runBlocking { stopAndUnregisterMcpRuntime(buildMcpRuntimeShutdownPlan(pluginId)) }
                    return@forEach
                }
                AppLogger.d(TAG, "插件 $pluginId 的工具注册完成，共 ${toolsToRegister.size} 个")

            } catch (e: Exception) {
                AppLogger.e(TAG, "为插件 $pluginId 注册工具时发生异常", e)
            }
        }
        AppLogger.d(TAG, "所有插件的工具注册流程完成")
    }

    /**
     * 反注册插件对应的运行时服务器与工具，避免禁用后仍出现在系统提示词。
     */
    private data class McpRuntimeShutdownPlan(
        val pluginId: String,
        val serviceName: String?,
        val serverNames: Set<String>,
    )

    private fun buildMcpRuntimeShutdownPlan(pluginId: String): McpRuntimeShutdownPlan {
        val pluginMetadata = mcpLocalServer.getPluginMetadata(pluginId)
        val pluginConfig = mcpLocalServer.getPluginConfig(pluginId)
        val nestedServerNames = mutableSetOf<String>()
        if (pluginConfig.isNotBlank()) {
            runCatching {
                val root = JsonParser.parseString(pluginConfig).asJsonObject
                root.getAsJsonObject("mcpServers")?.keySet()?.let(nestedServerNames::addAll)
            }.onFailure { e ->
                AppLogger.w(TAG, "Failed to parse plugin config for $pluginId: ${e.message}")
            }
        }
        val serviceName = pluginMetadata?.let { metadata ->
            val baseServerName = metadata.name.replace(" ", "_").lowercase()
                .ifEmpty { pluginId.substringAfterLast('/').lowercase() }
            if (metadata.type == "local") {
                MCPConfigGenerator().extractServerNameFromConfig(pluginConfig) ?: baseServerName
            } else {
                baseServerName
            }
        }
        return McpRuntimeShutdownPlan(
            pluginId = pluginId,
            serviceName = serviceName,
            serverNames = nestedServerNames + pluginId,
        )
    }

    private fun unregisterMcpRuntimeEntries(plan: McpRuntimeShutdownPlan) {
        val toolHandler = AIToolHandler.getInstance(context)
        val toolPrefix = "${plan.pluginId}:"
        val toolNamesToRemove = toolHandler.getAllToolNames().filter { it.startsWith(toolPrefix) }
        toolNamesToRemove.forEach(toolHandler::unregisterTool)
        val mcpManager = MCPManager.getInstance(context)
        plan.serverNames.forEach(mcpManager::unregisterServer)
        AppLogger.d(
            TAG,
            "Runtime MCP entries removed for ${plan.pluginId}, tools=${toolNamesToRemove.size}, servers=${plan.serverNames.size}"
        )
    }

    fun unregisterToolsForPlugins(pluginIds: List<String>) {
        if (pluginIds.isEmpty()) return

        pluginIds.forEach { pluginId ->
            try {
                unregisterMcpRuntimeEntries(buildMcpRuntimeShutdownPlan(pluginId))
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to unregister runtime MCP entries for $pluginId", e)
            }
        }
    }

    fun unregisterAllRuntimeMcpEntries() {
        val toolHandler = AIToolHandler.getInstance(context)
        val mcpManager = MCPManager.getInstance(context)
        val registeredServerNames = mcpManager.getRegisteredServers().keys
        toolHandler.getAllToolNames()
            .filter { toolName -> toolHandler.getToolExecutor(toolName) is MCPToolExecutor }
            .forEach(toolHandler::unregisterTool)
        registeredServerNames.forEach(mcpManager::unregisterServer)
    }

    /**
     * Stops bridge, manager and tool registrations without changing persisted MCP settings.
     *
     * @param unregisterBridge 为 true 时调用 [MCPBridge.unregisterMcpService] 从桥接注册表
     * 移除服务（用于永久删除插件/远程服务器，避免 unspawn 在 100ms 后恢复注册表条目）；
     * 为 false 时仅 [MCPBridge.unspawnMcpService] 停止进程但保留注册（用于禁用/旧版读取
     * 开关等可重新启用的场景）。
     */
    private suspend fun stopAndUnregisterMcpRuntime(
        plan: McpRuntimeShutdownPlan,
        unregisterBridge: Boolean = false,
    ) {
        // a. 停止或注销桥接服务（若存在）；失败不阻塞后续步骤
        try {
            if (plan.serviceName != null) {
                val bridge = MCPBridge.getInstance(context)
                if (unregisterBridge) {
                    bridge.unregisterMcpService(plan.serviceName)
                } else {
                    bridge.unspawnMcpService(plan.serviceName)
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "停止或注销桥接MCP服务失败: ${plan.pluginId}", e)
        }

        // b/c. 注销 MCPManager 服务器与 AIToolHandler 工具
        try {
            unregisterMcpRuntimeEntries(plan)
        } catch (e: Exception) {
            AppLogger.e(TAG, "注销 ${plan.pluginId} 的运行时MCP条目失败", e)
        }

        AppLogger.d(TAG, "MCP服务器运行时已停止并注销: ${plan.pluginId}")
    }

    /**
     * Stops a server and persists the user's explicit disabled state. Legacy compatibility
     * shutdowns use [stopAndUnregisterMcpRuntime] instead so toggling the read source off does not
     * create an internal write-on-copy override that shadows the legacy server when re-enabled.
     */
    suspend fun stopAndUnregisterMcpServer(pluginId: String) {
        stopAndUnregisterMcpRuntime(buildMcpRuntimeShutdownPlan(pluginId))

        // Persist explicit user shutdowns so automatic activation cannot restart the server.
        try {
            mcpLocalServer.setServerEnabled(pluginId, false)
        } catch (e: Exception) {
            AppLogger.e(TAG, "标记禁用失败: $pluginId", e)
        }

        AppLogger.d(TAG, "MCP服务器已停止并注销: $pluginId")
    }

    /**
     * Legacy MCP 读取开关变更入口（设置页切换后调用）。
     *
     * - 开启：重新加载旧版配置并合并进有效配置。
     * - 关闭：先抑制"仅存在于旧版"的运行时激活并捕获清理信息，再清空有效配置，最后
     *   停止/注销运行时。这里不持久化 disabled，避免生成遮蔽旧版配置的内部副本。
     */
    suspend fun onLegacyReadSwitchChanged(nowEnabled: Boolean) = withContext(Dispatchers.IO) {
        legacyReadSwitchMutex.withLock {
            val legacyOnlyIdsBeforeSwitch =
                if (nowEnabled) emptySet() else mcpLocalServer.getLegacyOnlyServerIds()
            val newlySuppressedIds =
                if (nowEnabled) {
                    emptySet()
                } else {
                    McpRuntimeActivationGate.suppressLegacy(legacyOnlyIdsBeforeSwitch)
                }
            val shutdownPlans =
                if (nowEnabled) {
                    emptyList()
                } else {
                    val mcpManager = MCPManager.getInstance(context)
                    legacyOnlyIdsBeforeSwitch
                        .map(::buildMcpRuntimeShutdownPlan)
                        .filter { plan ->
                            mcpLocalServer.isServerEnabled(plan.pluginId) ||
                                plan.serverNames.any(mcpManager::isServerRegistered)
                        }
                }

            // Publish the new effective config first. On disable this closes the automatic
            // activation guard before runtime entries are removed; the captured plans retain the
            // legacy metadata and nested server names needed for cleanup.
            try {
                mcpLocalServer.onLegacyReadSwitchChanged(nowEnabled)
            } catch (e: Exception) {
                if (!nowEnabled) {
                    McpRuntimeActivationGate.rollbackSuppression(newlySuppressedIds)
                }
                throw e
            }
            if (nowEnabled) {
                McpRuntimeActivationGate.resumeLegacyReads()
            }

            if (!nowEnabled) {
                shutdownPlans.forEach { plan ->
                    try {
                        stopAndUnregisterMcpRuntime(plan)
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "停止旧版专属MCP服务器失败: ${plan.pluginId}", e)
                    }
                }
                AppLogger.d(TAG, "旧版MCP读取已关闭，停止 ${shutdownPlans.size} 个旧版专属服务器")
            }

            loadPluginsFromMCPLocalServer()
            if (nowEnabled) {
                val idsToRestore = mcpLegacyRuntimeRestoreIds(
                    legacyOnlyIds = mcpLocalServer.getLegacyOnlyServerIds(),
                    installedIds = _installedPluginIds.value,
                    isEnabled = mcpLocalServer::isServerEnabled,
                )
                registerToolsForLoadedPlugins(idsToRestore)
                AppLogger.d(TAG, "旧版MCP读取已开启，恢复 ${idsToRestore.size} 个旧版专属服务器")
            }
        }
    }

    private fun getToolsForPlugin(pluginId: String): List<UnifiedToolInfo> {
        // 1. 检查缓存
        val cachedTools = mcpLocalServer.getCachedTools(pluginId)
        if (cachedTools != null && cachedTools.isNotEmpty()) {
            AppLogger.d(TAG, "从缓存为插件 $pluginId 获取了 ${cachedTools.size} 个工具")
            return cachedTools.map {
                UnifiedToolInfo(it.name, it.description, it.inputSchema)
            }
        }

        // 2. 如果没有缓存，动态获取
        AppLogger.d(TAG, "插件 $pluginId 无工具缓存，使用动态连接方式获取")
        val mcpManager = MCPManager.getInstance(context)
        val serverConfig = mcpManager.getRegisteredServers()[pluginId]
        if (serverConfig == null) {
            AppLogger.e(TAG, "无法在MCPManager中找到服务器 $pluginId 的配置")
            return emptyList()
        }

        val mcpLoadResult = MCPPackage.loadFromServer(context, serverConfig)
        val mcpPackage = mcpLoadResult.mcpPackage
        if (mcpPackage == null) {
            AppLogger.w(
                TAG,
                "无法从服务器 $pluginId 获取MCP包: ${mcpLoadResult.errorMessage ?: "unknown reason"}"
            )
            return emptyList()
        }

        val toolPackage = mcpPackage.toToolPackage()
        return toolPackage.tools.map {
            val schemaParams = it.parameters.map { param ->
                mapOf(
                    "name" to param.name,
                    "description" to param.description.resolve(context),
                    "type" to param.type,
                    "required" to param.required
                )
            }
            UnifiedToolInfo(
                name = it.name,
                description = it.description.resolve(context),
                inputSchema = Gson().toJson(schemaParams) // 假设 MCPToolExecutor 可以处理
            )
        }
    }
}

// ==================== 数据类定义 ====================

/**
 * Validates a marketplace/local-ZIP plugin ID as a relative package path. Nested IDs such as
 * `owner/repository` remain supported, while absolute paths, empty segments and traversal are
 * rejected before any recursive delete, extraction, read or cache write.
 */
internal fun isSafeMcpPluginId(pluginId: String): Boolean {
    val normalized = pluginId.replace('\\', '/')
    if (
        normalized.isEmpty() ||
        normalized.startsWith('/') ||
        Regex("^[A-Za-z]:").containsMatchIn(normalized)
    ) {
        return false
    }
    return normalized.split('/').all(::isSafeMcpPathSegment)
}

private fun isSafeMcpPathSegment(segment: String): Boolean =
    segment.isNotEmpty() &&
        segment == segment.trim() &&
        segment != "." &&
        segment != ".." &&
        !segment.endsWith('.') &&
        Regex("^[A-Za-z0-9@._+\\-]+$").matches(segment)

internal fun resolveMcpPackageDirectory(root: File, pluginId: String): File? {
    if (!isSafeMcpPluginId(pluginId)) return null
    return runCatching {
        val canonicalRoot = root.canonicalFile
        val candidate =
            pluginId.replace('\\', '/').split('/')
                .fold(canonicalRoot) { parent, segment -> File(parent, segment) }
                .canonicalFile
        candidate.takeIf { it.path.startsWith(canonicalRoot.path + File.separator) }
    }.getOrNull()
}

internal fun safeMcpTempFile(cacheDir: File, pluginId: String, purpose: String): File? {
    if (!isSafeMcpPluginId(pluginId)) return null
    val digest =
        MessageDigest.getInstance("SHA-256")
            .digest(pluginId.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
    return File(cacheDir, "mcp_${digest}_$purpose.zip")
}

/** Resolves an archive entry below [targetDir], rejecting absolute and traversal names. */
internal fun resolveMcpZipEntryTarget(targetDir: File, entryName: String): File? {
    if (entryName.indexOf('\\') >= 0) return null
    val normalized = entryName.trimEnd('/')
    if (
        normalized.isBlank() ||
        normalized.indexOf('\u0000') >= 0 ||
        normalized.startsWith('/') ||
        Regex("^[A-Za-z]:").containsMatchIn(normalized) ||
        normalized.split('/').any { it == ".." }
    ) {
        return null
    }
    return runCatching {
        val canonicalRoot = targetDir.canonicalFile
        val candidate = File(canonicalRoot, normalized).canonicalFile
        candidate.takeIf { it.path.startsWith(canonicalRoot.path + File.separator) }
    }.getOrNull()
}

internal fun mcpLegacyRuntimeRestoreIds(
    legacyOnlyIds: Set<String>,
    installedIds: Set<String>,
    isEnabled: (String) -> Boolean,
): List<String> = legacyOnlyIds
    .asSequence()
    .filter { it in installedIds && isEnabled(it) }
    .sorted()
    .toList()

/** 统一的工具信息数据类 */
private data class UnifiedToolInfo(
    val name: String,
    val description: String,
    val inputSchema: String
)

/** 安装进度状态 */
sealed class InstallProgress {
    object Preparing : InstallProgress()
    data class Downloading(val progress: Int) : InstallProgress() // -1 表示未知进度
    data class Extracting(val progress: Int) : InstallProgress() // -1 表示未知进度
    object Finished : InstallProgress()
}

/** 安装结果 */
sealed class InstallResult {
    data class Success(val pluginPath: String) : InstallResult()
    data class Error(val message: String) : InstallResult()
}
