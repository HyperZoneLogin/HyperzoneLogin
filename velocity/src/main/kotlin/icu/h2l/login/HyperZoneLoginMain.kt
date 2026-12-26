/*
 * This file is part of HyperZoneLogin, licensed under the GNU Affero General Public License v3.0 or later.
 *
 * Copyright (C) ksqeib (庆灵) <ksqeib@qq.com>
 * Copyright (C) contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package icu.h2l.login

// Module implementations (auth-offline, auth-yggd, data-merge) are now separate plugins
// and will register themselves with the main plugin at runtime. Do not import them here.
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.proxy.ProxyServer
import icu.h2l.api.HyperZoneApi
import icu.h2l.api.command.HyperChatCommandManager
import icu.h2l.api.command.HyperChatCommandRegistration
import icu.h2l.api.config.HZLConfig
import icu.h2l.api.config.HZLConfigRegistry
import icu.h2l.api.message.HyperZoneMessageServiceProvider
import icu.h2l.api.module.HyperSubModule
import icu.h2l.api.net.BackendChannelHandlerRegistry
import icu.h2l.api.net.HyperZoneNet
import icu.h2l.api.player.HyperZonePlayerAccessor
import icu.h2l.api.profile.HyperZoneCredentialFlowProvider
import icu.h2l.api.profile.CredentialChannelRegistryProvider
import icu.h2l.api.profile.HyperZoneUserServiceProvider
import icu.h2l.api.util.ConfigCommentTranslatorProvider
import icu.h2l.login.config.i18n.ConfigCommentI18nService
import icu.h2l.api.vServer.HyperZoneVServerAdapter
import icu.h2l.login.command.BindCodeCommandRegistrar
import icu.h2l.login.command.HyperZoneLoginCommand
import icu.h2l.login.command.RenameCommand
import icu.h2l.login.command.UnbindCommand
import icu.h2l.login.config.*
import icu.h2l.login.database.DatabaseConfig
import icu.h2l.login.database.helper.BindingCodeDatabaseHelper
import icu.h2l.login.database.helper.InGameProfileDatabaseHelper
import icu.h2l.login.database.helper.UserDatabaseHelper
import icu.h2l.login.database.migration.LegacySchemaMigrator
import icu.h2l.login.inject.network.VelocityNetworkModule
import icu.h2l.login.listener.*
import icu.h2l.login.manager.HyperChatCommandManagerImpl
import icu.h2l.login.manager.HyperZonePlayerManager
import icu.h2l.login.manager.LoginManager
import icu.h2l.login.message.MessageKeys
import icu.h2l.login.message.MessageService
import icu.h2l.login.module.EmbeddedModuleRegistry
import icu.h2l.login.module.EmbeddedModuleSpec
import icu.h2l.login.profile.CredentialChannelRegistryImpl
import icu.h2l.login.profile.InGameProfileSyncService
import icu.h2l.login.profile.UserBindingCodeService
import icu.h2l.login.profile.UserUnbindService
import icu.h2l.login.profile.VelocityHyperZoneUserService
import icu.h2l.login.util.isSnapshotPluginVersion
import icu.h2l.login.util.readRuntimePluginVersion
import icu.h2l.login.util.registerApiLogger
import icu.h2l.login.vServer.backend.BackendAuthHoldListener
import icu.h2l.login.vServer.backend.compat.BackendLoginProfileReplaceListener
import icu.h2l.login.vServer.backend.compat.BackendProfileLayerCompatListener
import icu.h2l.login.vServer.backend.compat.BackendRuntimeProfileCompensator
import icu.h2l.login.vServer.command.ExitVServerCommand
import icu.h2l.login.vServer.command.OverVServerCommand
import icu.h2l.login.vServer.outpre.OutPreVServerAuth
import net.kyori.adventure.text.logger.slf4j.ComponentLogger
import java.nio.file.Files
import java.nio.file.Path

@Suppress("ANNOTATION_WILL_BE_APPLIED_ALSO_TO_PROPERTY_OR_FIELD")
class HyperZoneLoginMain(
    private val server: ProxyServer,
    val logger: ComponentLogger,
    val dataDirectory: Path,
    private val plugin: HyperZoneApi
) {
    var activeVServerAdapter: HyperZoneVServerAdapter? = null
    lateinit var databaseManager: icu.h2l.login.database.DatabaseManager
    lateinit var userService: VelocityHyperZoneUserService
    lateinit var backendRuntimeProfileCompensator: BackendRuntimeProfileCompensator
    lateinit var credentialChannelRegistry: CredentialChannelRegistryImpl
    lateinit var bindingCodeService: UserBindingCodeService
    lateinit var inGameProfileSyncService: InGameProfileSyncService
    lateinit var messageService: MessageService
    lateinit var loginManager: LoginManager

    /** 核心配置（`core.conf`）。 */
    private val coreConfig: HZLConfig<CoreConfig> by lazy {
        HZLConfig("core", dataDirectory) { CoreConfig() }
    }

    val serverAdapter: HyperZoneVServerAdapter?
        get() = activeVServerAdapter
    val hyperZonePlayers: HyperZonePlayerAccessor
        get() = HyperZonePlayerManager
    val chatCommandManager: HyperChatCommandManager
        get() = HyperChatCommandManagerImpl

    /** 供子模块注册后端 channel handler 的网络能力入口。 */
    val net: HyperZoneNet
        get() = netProvider

    private val netProvider: HyperZoneNet = object : HyperZoneNet {
        override val backendChannelHandlers: BackendChannelHandlerRegistry
            get() = backendChannelHandlersHolder
                ?: throw IllegalStateException("后端 channel handler 注册器尚未初始化")
    }

    @Volatile
    private var backendChannelHandlersHolder: BackendChannelHandlerRegistry? = null

    /** 由核心网络注入模块安装后端 initializer 后写入。 */
    fun setBackendChannelHandlers(registry: BackendChannelHandlerRegistry) {
        backendChannelHandlersHolder = registry
    }

    companion object {
        private lateinit var instance: HyperZoneLoginMain

        @JvmStatic
        fun getCoreConfig(): CoreConfig = instance.coreConfig.get()

        @JvmStatic
        fun getInstance(): HyperZoneLoginMain = instance

    }

    init {
        instance = this
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    fun onEnable(event: ProxyInitializeEvent) {
        registerApiLogger()
        // ── 第一步：加载启动前置配置（不受 i18n 影响，硬编码提示）──────────────────────
        val startConfig = StartConfigLoader.load(dataDirectory)
        if (!startConfig.ready) {
            logger.error("================================================================")
            logger.error("  你看起来似乎还没准备好，请先配置 start.conf 再继续使用 HyperZoneLogin")
            logger.error("  It seems you are not ready yet.")
            logger.error("  Please configure start.conf before using HyperZoneLogin.")
            logger.error("================================================================")
            return
        }
        // ── 第二步：初始化配置注释 i18n 服务，core.conf 加载前使用 start.conf 中的 language ──────────
        ConfigCommentTranslatorProvider.bind(ConfigCommentI18nService(dataDirectory, logger) {
            if (coreConfig.isLoaded()) coreConfig.get().messages.defaultLocale else startConfig.language
        })
        loadCoreConfig()
        credentialChannelRegistry = CredentialChannelRegistryImpl()
        messageService = MessageService(dataDirectory, logger)
        messageService.reload()
        HyperZoneMessageServiceProvider.bind(messageService)
        connectDatabase()
        val legacySchemaMigrator = LegacySchemaMigrator(databaseManager, databaseManager.tablePrefix)
        legacySchemaMigrator.migrateStructure()
        // 创建基础表（User 表等）
        createBaseTables()
        val userDatabaseHelper = UserDatabaseHelper(databaseManager, databaseManager.getUserTable())
        val inGameProfileDatabaseHelper = InGameProfileDatabaseHelper(
            databaseManager,
            databaseManager.getInGameProfileTable(),
        )
        legacySchemaMigrator.migrateLegacyUserData(userDatabaseHelper, inGameProfileDatabaseHelper)
        legacySchemaMigrator.dropLegacyUserColumns()
        val bindingCodeDatabaseHelper = BindingCodeDatabaseHelper(
            databaseManager,
            databaseManager.getBindingCodeTable(),
        )
        userService = VelocityHyperZoneUserService(
            userDatabaseHelper,
            inGameProfileDatabaseHelper,
            bindingCodeDatabaseHelper,
        )
        HyperZoneUserServiceProvider.bind(userService)
        inGameProfileSyncService = InGameProfileSyncService(server, userService)
        loginManager = LoginManager(server, userService)
        HyperZoneCredentialFlowProvider.bind(loginManager)
        backendRuntimeProfileCompensator = BackendRuntimeProfileCompensator(logger)
        bindingCodeService = UserBindingCodeService(
            bindingCodeDatabaseHelper,
            userService,
            loginManager,
        )
        CredentialChannelRegistryProvider.bind(credentialChannelRegistry)

        activeVServerAdapter = null

        val config = coreConfig.get()
        val configuredMode = normalizeVServerMode(config.vServer.mode)
        val configuredFallback = config.vServer.backend.fallbackAuthServer.trim()
        val configuredOutPreAuthAddress = config.vServer.outpre.resolveOutpreAuthAddress()
        if (configuredOutPreAuthAddress != null && configuredMode == "outpre") {
            val outPreAdapter = OutPreVServerAuth(server)
            activeVServerAdapter = outPreAdapter
            outPreAdapter.init(plugin)
            logger.info(
                "Using outpre waiting-area adapter on direct auth endpoint '{}' ({})",
                config.vServer.outpre.outpreAuthTargetLabel(),
                configuredOutPreAuthAddress,
            )
        } else if (configuredFallback.isNotBlank() && configuredMode == "backend") {
            activeVServerAdapter = BackendAuthHoldListener(server)
            logger.info("Using backend auth hold server '$configuredFallback'")
        } else {
            logger.error(
                if (configuredMode == "outpre") {
                    "Invalid outpre server configuration. Players won't be authorized."
                } else {
                    "Invalid auth server backend configuration. Players won't be authorized."
                }
            )
        }

        HyperChatCommandManagerImpl.bindVServer(proxy, activeVServerAdapter)
        activeVServerAdapter?.let { proxy.eventManager.register(plugin, it) }
        proxy.eventManager.register(plugin, UnAttachedPlayerListener(plugin))

        chatCommandManager.register(
            HyperChatCommandRegistration(
                name = "exit",
                executor = ExitVServerCommand()
            )
        )
        chatCommandManager.register(
            HyperChatCommandRegistration(
                name = "rename",
                executor = RenameCommand(),
                brigadier = RenameCommand.brigadier()
            )
        )
        BindCodeCommandRegistrar.register(chatCommandManager, bindingCodeService)
        chatCommandManager.register(
            HyperChatCommandRegistration(
                name = "unbind",
                aliases = setOf("unlink"),
                executor = UnbindCommand(UserUnbindService(userService, messageService)),
            )
        )
        chatCommandManager.register(
            HyperChatCommandRegistration(
                name = "over",
                executor = OverVServerCommand()
            )
        )

//        网络注入：核心基础设施，直接加载，不走子模块系统
        VelocityNetworkModule.install(plugin)

//        最后加载嵌入式子模块
        registerConfiguredEmbeddedModules()
        // External modules (auth-offline, auth-yggd, data-merge) will be loaded as
        // separate Velocity plugins and should call `registerModule(...)` on this
        // main plugin during their own initialization.
        val hzlCommand = HyperZoneLoginCommand(bindingCodeService).createCommand()
        val hzlCommandMeta = proxy.commandManager.metaBuilder(hzlCommand).build()
        proxy.commandManager.register(hzlCommandMeta, hzlCommand)
        if (activeVServerAdapter?.needsBackendInitialProfileCompat() == true) {
            proxy.eventManager.register(plugin, BackendProfileLayerCompatListener())
            proxy.eventManager.register(plugin, BackendLoginProfileReplaceListener())
        }
        proxy.eventManager.register(plugin, AttachedUserInitialGameProfileListener())
        proxy.eventManager.register(plugin, LoginProfileReplaceDefaultListener())
        proxy.eventManager.register(plugin, backendRuntimeProfileCompensator)
        proxy.eventManager.register(plugin, LoginVerifyListener())
        proxy.eventManager.register(plugin, PlayerAreaLifecycleListener)
        proxy.eventManager.register(plugin, HyperZonePlayerManager)

        logInternalTestWarning()

    }

    val proxy: ProxyServer
        get() = server

    fun registerModule(module: HyperSubModule, api: HyperZoneApi) {
        try {
            module.register(api)
            logger.info("模块加载成功: ${module.javaClass.name}")
        } catch (e: Exception) {
            logger.error("加载模块 ${module.javaClass.name} 失败: ${e.message}", e)
        }
    }

    private fun registerConfiguredEmbeddedModules() {
        registerBackendHzlimboEmbeddedModule()
        val config = coreConfig.get()
        registerEmbeddedModule(EmbeddedModuleRegistry.authFloodgate, config.modules.authFloodgate)
        registerEmbeddedModule(EmbeddedModuleRegistry.authOffline, config.modules.authOffline)
        registerEmbeddedModule(EmbeddedModuleRegistry.authYggd, config.modules.authYggd)
        registerEmbeddedModule(EmbeddedModuleRegistry.safe, config.modules.safe)
        registerEmbeddedModule(EmbeddedModuleRegistry.profileSkin, config.modules.profileSkin)
        registerEmbeddedModule(EmbeddedModuleRegistry.dataMerge, config.modules.dataMerge)
        registerEmbeddedModule(EmbeddedModuleRegistry.helperChatSession, config.modules.helperChatSession)
    }

    private fun registerBackendHzlimboEmbeddedModule() {
        val spec = EmbeddedModuleRegistry.backendHzlimbo
        val config = coreConfig.get()
        if (!config.modules.backendHzlimbo) {
            registerEmbeddedModule(spec, false)
            return
        }

        val configuredMode = normalizeVServerMode(config.vServer.mode)
        if (configuredMode != "outpre") {
            logger.info("内置模块已禁用: ${spec.displayName} (vServer.mode=$configuredMode，仅 outpre 模式启用)")
            return
        }

        registerEmbeddedModule(spec, true)
    }

    private fun registerEmbeddedModule(spec: EmbeddedModuleSpec, enabled: Boolean) {
        if (!enabled) {
            logger.info("内置模块已禁用: ${spec.displayName} (modules.conf -> ${spec.configKey}=false)")
            return
        }

        if (proxy.pluginManager.getPlugin(spec.externalPluginId).isPresent) {
            logger.info("检测到外部插件 ${spec.externalPluginId}，跳过内置模块 ${spec.displayName}")
            return
        }

        val missingRequiredPlugins = spec.requiredPluginIds.filter { requiredPluginId ->
            !proxy.pluginManager.getPlugin(requiredPluginId).isPresent
        }
        if (missingRequiredPlugins.isNotEmpty()) {
            logger.info(
                "内置模块 ${spec.displayName} 依赖插件缺失: ${missingRequiredPlugins.joinToString()}，已跳过"
            )
            return
        }

        val embeddedModule = try {
            EmbeddedModuleRegistry.instantiate(spec, javaClass.classLoader)
        } catch (e: Throwable) {
            logger.error("内置模块 ${spec.displayName} 实例化失败: ${e.message}", e)
            return
        }

        if (embeddedModule == null) {
            logger.info("当前主 jar 未内置模块 ${spec.displayName}，已跳过；如需单文件分发，请使用 monolith 产物")
            return
        }

        registerModule(embeddedModule, plugin)
    }


    /**
     * Trigger re-join authentication flow in the active waiting-area implementation.
     */
    fun triggerVServerReJoinForPlayer(player: com.velocitypowered.api.proxy.Player) {
        serverAdapter?.reJoin(player)
            ?: messageService.send(player, MessageKeys.HzlCommand.AUTH_FLOW_UNAVAILABLE)
    }

    private fun normalizeVServerMode(rawMode: String): String {
        return when (rawMode.trim().lowercase()) {
            "", "auto", "limbo" -> {
                logger.warn("vServerMode='{}' is deprecated after Limbo removal; falling back to 'backend'", rawMode)
                "backend"
            }

            "outpre" -> "outpre"
            else -> "backend"
        }
    }

    private fun logInternalTestWarning() {
        val pluginVersion = readRuntimePluginVersion(javaClass.classLoader)
        if (!isSnapshotPluginVersion(pluginVersion)) {
            return
        }
        logger.warn("========================================")
        logger.warn("=== ⚠ 内测版本，可能有 bug，请勿分发 ===")
        logger.warn("========================================")
    }

    fun reloadRuntimeConfigs(): HZLConfigRegistry.BatchResult {
        val result = HZLConfigRegistry.reloadAll()
        ConfigCommentTranslatorProvider.getOrNull()?.reload()
        if (::messageService.isInitialized) {
            messageService.reload()
        }
        return result
    }

    private fun loadCoreConfig() {
        HZLConfigRegistry.register(coreConfig)
        coreConfig.reload()
    }

    private fun connectDatabase() {
        logger.info("正在初始化数据库...")

        val config = coreConfig.get()
        val dbConfig = when (config.database.type.uppercase()) {
            "SQLITE" -> {
                val dbPath = dataDirectory.resolve(config.database.sqlite.path)
                // 确保数据库文件的父目录存在
                dbPath.parent?.let { Files.createDirectories(it) }
                DatabaseConfig.sqlite(
                    path = dbPath.toString(),
                    tablePrefix = config.database.tablePrefix,
                    connectionTimeout = config.database.pool.connectionTimeout,
                    idleTimeout = config.database.pool.idleTimeout,
                    maxLifetime = config.database.pool.maxLifetime
                )
            }
            "MYSQL" -> {
                DatabaseConfig.mysql(
                    host = config.database.mysql.host,
                    port = config.database.mysql.port,
                    database = config.database.mysql.database,
                    username = config.database.mysql.username,
                    password = config.database.mysql.password,
                    tablePrefix = config.database.tablePrefix,
                    parameters = config.database.mysql.parameters,
                    driverClassName = config.database.mysql.driverClassName,
                    maximumPoolSize = config.database.pool.maximumPoolSize,
                    minimumIdle = config.database.pool.minimumIdle,
                    connectionTimeout = config.database.pool.connectionTimeout,
                    idleTimeout = config.database.pool.idleTimeout,
                    maxLifetime = config.database.pool.maxLifetime
                )
            }
            "MARIADB" -> {
                DatabaseConfig.mariadb(
                    host = config.database.mariadb.host,
                    port = config.database.mariadb.port,
                    database = config.database.mariadb.database,
                    username = config.database.mariadb.username,
                    password = config.database.mariadb.password,
                    tablePrefix = config.database.tablePrefix,
                    parameters = config.database.mariadb.parameters,
                    driverClassName = config.database.mariadb.driverClassName,
                    maximumPoolSize = config.database.pool.maximumPoolSize,
                    minimumIdle = config.database.pool.minimumIdle,
                    connectionTimeout = config.database.pool.connectionTimeout,
                    idleTimeout = config.database.pool.idleTimeout,
                    maxLifetime = config.database.pool.maxLifetime
                )
            }
            "H2" -> {
                throw IllegalArgumentException(
                    "核心模块已不再支持 H2 数据库，请改用 SQLITE/MYSQL/MARIADB。若需要读取旧 H2 数据，请使用 data-merge 模块。"
                )
            }
            else -> {
                logger.error("不支持的数据库类型: ${config.database.type}, 使用默认 SQLite")
                val dbPath = dataDirectory.resolve(config.database.sqlite.path)
                // 确保数据库文件的父目录存在
                dbPath.parent?.let { Files.createDirectories(it) }
                DatabaseConfig.sqlite(
                    path = dbPath.toString(),
                    tablePrefix = config.database.tablePrefix
                )
            }
        }
        
        databaseManager = icu.h2l.login.database.DatabaseManager(
            config = dbConfig,
            proxy = proxy
        )
        
        databaseManager.connect()
        
        logger.info("数据库连接完成")
    }
    
    private fun createBaseTables() {
        logger.info("正在创建基础数据表...")
        databaseManager.createBaseTables()
        logger.info("基础数据表创建完成")
    }
}
