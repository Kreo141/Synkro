package com.synkro.server.di

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.room.Room
import com.synkro.server.BuildConfig
import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.privileges.AndroidDeviceStatusProvider
import com.synkro.server.core.privileges.AndroidPermissionProbe
import com.synkro.server.core.privileges.AndroidShizukuStateManager
import com.synkro.server.core.privileges.CapabilityRegistry
import com.synkro.server.core.privileges.DefaultCapabilityRegistry
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.privileges.SharedPrefsOwnerMasterSwitchesStore
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.auth.ChallengeService
import com.synkro.server.core.server.auth.JwtSigningKeyProvider
import com.synkro.server.core.server.auth.PairedClientRepository
import com.synkro.server.core.server.auth.PairingApprovalHandler
import com.synkro.server.core.server.auth.PairingService
import com.synkro.server.core.server.auth.RefreshTokenRepository
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.http.BatteryController
import com.synkro.server.core.server.http.CapabilitiesProvider
import com.synkro.server.core.server.http.CommandsController
import com.synkro.server.core.server.http.ConnectivityController
import com.synkro.server.core.server.http.DeviceStatusProvider
import com.synkro.server.core.server.http.FilesController
import com.synkro.server.core.server.http.LocationController
import com.synkro.server.core.server.http.NotificationsController
import com.synkro.server.core.server.http.SmsController
import com.synkro.server.core.server.http.SynkroHttpServer
import com.synkro.server.core.server.http.SynkroServerConfig
import com.synkro.server.core.server.http.SynkroServerDependencies
import com.synkro.server.core.server.stream.SbspStreamServer
import com.synkro.server.core.server.stream.StreamBackendProvider
import com.synkro.server.core.server.stream.StreamPolicyProvider
import com.synkro.server.core.server.stream.StreamSessionManager
import com.synkro.server.core.server.tls.TlsCertificateProvider
import com.synkro.server.core.server.ws.WsSessionRegistry
import com.synkro.server.feature.battery.AndroidBatteryLocalNotifier
import com.synkro.server.feature.battery.BatteryConfigStore
import com.synkro.server.feature.battery.BatteryLocalNotifier
import com.synkro.server.feature.battery.BatteryMonitorEngine
import com.synkro.server.feature.battery.BatteryPowerSaveHooks
import com.synkro.server.feature.battery.BatteryReceiver
import com.synkro.server.feature.battery.SharedPrefsBatteryConfigStore
import com.synkro.server.feature.commands.AndroidCommandProcessRunner
import com.synkro.server.feature.commands.CommandProcessRunner
import com.synkro.server.feature.commands.RemoteCommandEngine
import com.synkro.server.feature.connectivity.ConnectivityEngine
import com.synkro.server.feature.connectivity.ConnectivityMonitor
import com.synkro.server.feature.connectivity.RadioCommandExecutor
import com.synkro.server.feature.connectivity.ShizukuRadioCommandExecutor
import com.synkro.server.feature.files.AndroidMediaStoreScanner
import com.synkro.server.feature.files.AndroidStorageRootProvider
import com.synkro.server.feature.files.FileManagerEngine
import com.synkro.server.feature.files.MediaStoreScanner
import com.synkro.server.feature.files.StorageRootProvider
import com.synkro.server.feature.location.AndroidLocationForegroundServiceController
import com.synkro.server.feature.location.FrameworkLocationEngine
import com.synkro.server.feature.location.LocationConfigStore
import com.synkro.server.feature.location.LocationEngine
import com.synkro.server.feature.location.LocationForegroundServiceController
import com.synkro.server.feature.location.LocationHistoryRepository
import com.synkro.server.feature.location.LocationMonitoringEngine
import com.synkro.server.feature.location.LocationServiceHub
import com.synkro.server.feature.location.SharedPrefsLocationConfigStore
import com.synkro.server.feature.notifications.AndroidAppIconLoader
import com.synkro.server.feature.notifications.AppIconCache
import com.synkro.server.feature.notifications.NotificationMirrorEngine
import com.synkro.server.feature.notifications.NotificationMirrorHub
import com.synkro.server.feature.screen.shizuku.ShizukuScrcpyStreamBackendProvider
import com.synkro.server.feature.sms.AndroidSmsDispatchAdapter
import com.synkro.server.feature.sms.AndroidSmsRepository
import com.synkro.server.feature.sms.SmsDispatchAdapter
import com.synkro.server.feature.sms.SmsManagerEngine
import com.synkro.server.feature.sms.SmsRepository
import com.synkro.server.data.db.AuditLogDao
import com.synkro.server.data.db.LocationHistoryDao
import com.synkro.server.data.db.PairedClientDao
import com.synkro.server.data.db.RefreshTokenFamilyDao
import com.synkro.server.data.db.RoomAuditLogRepository
import com.synkro.server.data.db.RoomLocationHistoryRepository
import com.synkro.server.data.db.RoomPairedClientRepository
import com.synkro.server.data.db.RoomRefreshTokenRepository
import com.synkro.server.data.db.SynkroDatabase
import com.synkro.server.data.prefs.PairingApprovalCoordinator
import com.synkro.server.data.prefs.SynkroPreferences
import com.synkro.server.tls.AndroidKeystoreJwtKeyProvider
import com.synkro.server.tls.AndroidKeystoreTlsProvider
import com.synkro.server.ui.AndroidServerControlActions
import com.synkro.server.ui.HostAddressProvider
import com.synkro.server.ui.LocalHostAddressProvider
import com.synkro.server.ui.ServerControlActions
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.Clock
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class ServerBindingsModule {
    @Binds
    @Singleton
    abstract fun bindTlsProvider(impl: AndroidKeystoreTlsProvider): TlsCertificateProvider

    @Binds
    @Singleton
    abstract fun bindJwtSigningKeyProvider(impl: AndroidKeystoreJwtKeyProvider): JwtSigningKeyProvider

    @Binds
    @Singleton
    abstract fun bindPairedClientRepository(impl: RoomPairedClientRepository): PairedClientRepository

    @Binds
    @Singleton
    abstract fun bindRefreshTokenRepository(impl: RoomRefreshTokenRepository): RefreshTokenRepository

    @Binds
    @Singleton
    abstract fun bindAuditLogRepository(impl: RoomAuditLogRepository): AuditLogRepository

    @Binds
    @Singleton
    abstract fun bindPairingApprovalHandler(impl: PairingApprovalCoordinator): PairingApprovalHandler

    @Binds
    @Singleton
    abstract fun bindShizukuStateManager(impl: AndroidShizukuStateManager): ShizukuStateManager

    @Binds
    @Singleton
    abstract fun bindPermissionProbe(impl: AndroidPermissionProbe): PermissionProbe

    @Binds
    @Singleton
    abstract fun bindOwnerMasterSwitchesStore(
        impl: SharedPrefsOwnerMasterSwitchesStore,
    ): OwnerMasterSwitchesStore

    @Binds
    @Singleton
    abstract fun bindCapabilitiesProvider(impl: CapabilityRegistry): CapabilitiesProvider

    @Binds
    @Singleton
    abstract fun bindHostAddressProvider(impl: LocalHostAddressProvider): HostAddressProvider

    @Binds
    @Singleton
    abstract fun bindServerControlActions(impl: AndroidServerControlActions): ServerControlActions

    @Binds
    @Singleton
    abstract fun bindBatteryConfigStore(impl: SharedPrefsBatteryConfigStore): BatteryConfigStore

    @Binds
    @Singleton
    abstract fun bindBatteryLocalNotifier(impl: AndroidBatteryLocalNotifier): BatteryLocalNotifier

    @Binds
    @Singleton
    abstract fun bindNotificationsController(impl: NotificationMirrorEngine): NotificationsController

    @Binds
    @Singleton
    abstract fun bindBatteryController(impl: BatteryMonitorEngine): BatteryController

    @Binds
    @Singleton
    abstract fun bindConnectivityController(impl: ConnectivityEngine): ConnectivityController

    @Binds
    @Singleton
    abstract fun bindSmsRepository(impl: AndroidSmsRepository): SmsRepository

    @Binds
    @Singleton
    abstract fun bindSmsDispatchAdapter(impl: AndroidSmsDispatchAdapter): SmsDispatchAdapter

    @Binds
    @Singleton
    abstract fun bindSmsController(impl: SmsManagerEngine): SmsController

    @Binds
    @Singleton
    abstract fun bindLocationEngine(impl: FrameworkLocationEngine): LocationEngine

    @Binds
    @Singleton
    abstract fun bindLocationConfigStore(impl: SharedPrefsLocationConfigStore): LocationConfigStore

    @Binds
    @Singleton
    abstract fun bindLocationHistoryRepository(impl: RoomLocationHistoryRepository): LocationHistoryRepository

    @Binds
    @Singleton
    abstract fun bindLocationForegroundServiceController(
        impl: AndroidLocationForegroundServiceController,
    ): LocationForegroundServiceController

    @Binds
    @Singleton
    abstract fun bindLocationController(impl: LocationMonitoringEngine): LocationController

    @Binds
    @Singleton
    abstract fun bindStorageRootProvider(impl: AndroidStorageRootProvider): StorageRootProvider

    @Binds
    @Singleton
    abstract fun bindMediaStoreScanner(impl: AndroidMediaStoreScanner): MediaStoreScanner

    @Binds
    @Singleton
    abstract fun bindFilesController(impl: FileManagerEngine): FilesController

    @Binds
    @Singleton
    abstract fun bindCommandsController(impl: RemoteCommandEngine): CommandsController
}

@Module
@InstallIn(SingletonComponent::class)
object ServerProvidesModule {

    @Provides
    @Singleton
    fun provideClock(): Clock = Clock.systemUTC()

    @Provides
    @Singleton
    fun provideSynkroDatabase(@ApplicationContext context: Context): SynkroDatabase =
        Room.databaseBuilder(
            context,
            SynkroDatabase::class.java,
            SynkroDatabase.DATABASE_NAME,
        )
            .addMigrations(SynkroDatabase.MIGRATION_1_2)
            .build()

    @Provides
    fun providePairedClientDao(db: SynkroDatabase): PairedClientDao = db.pairedClientDao()

    @Provides
    fun provideRefreshTokenFamilyDao(db: SynkroDatabase): RefreshTokenFamilyDao =
        db.refreshTokenFamilyDao()

    @Provides
    fun provideAuditLogDao(db: SynkroDatabase): AuditLogDao = db.auditLogDao()

    @Provides
    fun provideLocationHistoryDao(db: SynkroDatabase): LocationHistoryDao = db.locationHistoryDao()

    @Provides
    @Singleton
    fun provideEventBus(clock: Clock): SynkroEventBus = InMemorySynkroEventBus(
        capacity = InMemorySynkroEventBus.DEFAULT_RING_BUFFER_CAPACITY,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideWsSessionRegistry(clock: Clock): WsSessionRegistry = WsSessionRegistry(clock = clock)

    @Provides
    @Singleton
    fun provideServerConfig(
        preferences: SynkroPreferences,
        clock: Clock,
    ): SynkroServerConfig = SynkroServerConfig(
        deviceId = preferences.deviceId,
        deviceName = Build.MODEL ?: "Android Device",
        serverVersion = BuildConfig.VERSION_NAME,
        bindHost = "0.0.0.0",
        port = ContractConstants.DEFAULT_HTTPS_PORT,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideDeviceStatusProvider(
        @ApplicationContext context: Context,
        config: SynkroServerConfig,
        clock: Clock,
    ): DeviceStatusProvider = AndroidDeviceStatusProvider(
        context = context,
        serverConfig = config,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideCapabilityRegistry(
        shizukuStateManager: ShizukuStateManager,
        permissionProbe: PermissionProbe,
        ownerSwitchesStore: OwnerMasterSwitchesStore,
        eventBus: SynkroEventBus,
        clock: Clock,
    ): CapabilityRegistry = DefaultCapabilityRegistry(
        shizukuStateManager = shizukuStateManager,
        permissionProbe = permissionProbe,
        ownerSwitches = ownerSwitchesStore,
        eventBus = eventBus,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideTokenService(
        config: SynkroServerConfig,
        signingKeyProvider: JwtSigningKeyProvider,
        pairedClientRepository: PairedClientRepository,
        refreshTokenRepository: RefreshTokenRepository,
        auditLogRepository: AuditLogRepository,
        wsSessionRegistry: WsSessionRegistry,
        streamSessionManager: StreamSessionManager,
        clock: Clock,
    ): TokenService = TokenService(
        deviceId = config.deviceId,
        signingKeyProvider = signingKeyProvider,
        pairedClientRepository = pairedClientRepository,
        refreshTokenRepository = refreshTokenRepository,
        auditLogRepository = auditLogRepository,
        revocationListener = { clientId ->
            streamSessionManager.onClientRevoked(clientId)
            wsSessionRegistry.onClientRevoked(clientId)
        },
        clock = clock,
    )

    @Provides
    @Singleton
    fun providePairingService(
        config: SynkroServerConfig,
        tlsProvider: TlsCertificateProvider,
        pairedClientRepository: PairedClientRepository,
        tokenService: TokenService,
        auditLogRepository: AuditLogRepository,
        approvalHandler: PairingApprovalHandler,
        clock: Clock,
    ): PairingService = PairingService(
        deviceId = config.deviceId,
        deviceName = config.deviceName,
        spkiSha256Provider = { tlsProvider.spkiSha256 },
        pairedClientRepository = pairedClientRepository,
        tokenService = tokenService,
        auditLogRepository = auditLogRepository,
        approvalHandler = approvalHandler,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideChallengeService(
        pairedClientRepository: PairedClientRepository,
        tokenService: TokenService,
        auditLogRepository: AuditLogRepository,
        clock: Clock,
    ): ChallengeService = ChallengeService(
        pairedClientRepository = pairedClientRepository,
        tokenService = tokenService,
        auditLogRepository = auditLogRepository,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideStreamPolicyProvider(
        ownerSwitchesStore: OwnerMasterSwitchesStore,
    ): StreamPolicyProvider = object : StreamPolicyProvider {
        override fun isScreenStreamEnabled(): Boolean = ownerSwitchesStore.current().screenStream
        override fun isScreenInputEnabled(): Boolean = ownerSwitchesStore.current().screenInput
    }

    @Provides
    @Singleton
    fun provideStreamBackendProvider(
        @ApplicationContext context: Context,
        shizukuStateManager: ShizukuStateManager,
        ownerSwitchesStore: OwnerMasterSwitchesStore,
        deviceStatusProvider: DeviceStatusProvider,
    ): StreamBackendProvider = ShizukuScrcpyStreamBackendProvider(
        context = context,
        shizukuStateManager = shizukuStateManager,
        ownerSwitchesStore = ownerSwitchesStore,
        deviceStatusProvider = deviceStatusProvider,
    )

    @Provides
    @Singleton
    fun provideStreamSessionManager(
        eventBus: SynkroEventBus,
        backendProvider: StreamBackendProvider,
        policyProvider: StreamPolicyProvider,
        clock: Clock,
    ): StreamSessionManager = StreamSessionManager(
        eventBus = eventBus,
        backendProvider = backendProvider,
        policyProvider = policyProvider,
        streamPortProvider = { ContractConstants.DEFAULT_STREAM_PORT },
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideAppIconCache(
        @ApplicationContext context: Context,
    ): AppIconCache = AppIconCache(
        loader = AndroidAppIconLoader(context = context),
    )

    @Provides
    @Singleton
    fun provideNotificationMirrorEngine(
        ownerSwitchesStore: OwnerMasterSwitchesStore,
        permissionProbe: PermissionProbe,
        eventBus: SynkroEventBus,
        iconCache: AppIconCache,
    ): NotificationMirrorEngine = NotificationMirrorEngine(
        ownerSwitches = ownerSwitchesStore,
        permissionProbe = permissionProbe,
        eventBus = eventBus,
        iconCache = iconCache,
        bridgeProvider = { NotificationMirrorHub.bridge() },
    ).also { engine ->
        NotificationMirrorHub.attachEngine(engine)
    }

    @Provides
    @Singleton
    fun provideBatteryPowerSaveHooks(
        streamSessionManager: StreamSessionManager,
    ): BatteryPowerSaveHooks = object : BatteryPowerSaveHooks {
        override suspend fun applyStreamCap(maxFps: Int, maxDimension: Int) {
            streamSessionManager.applyPowerSaveCap(maxFps = maxFps, maxDimension = maxDimension)
        }

        override suspend fun clearStreamCap() {
            streamSessionManager.clearPowerSaveCap()
        }
    }

    @Provides
    @Singleton
    fun provideBatteryMonitorEngine(
        configStore: BatteryConfigStore,
        eventBus: SynkroEventBus,
        powerSaveHooks: BatteryPowerSaveHooks,
        localNotifier: BatteryLocalNotifier,
        clock: Clock,
    ): BatteryMonitorEngine = BatteryMonitorEngine(
        configStore = configStore,
        eventBus = eventBus,
        powerSaveHooks = powerSaveHooks,
        localNotifier = localNotifier,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideBatteryReceiver(
        @ApplicationContext context: Context,
        engine: BatteryMonitorEngine,
        clock: Clock,
    ): BatteryReceiver = BatteryReceiver(
        context = context,
        engine = engine,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideConnectivityMonitor(
        @ApplicationContext context: Context,
        clock: Clock,
    ): ConnectivityMonitor = ConnectivityMonitor(
        context = context,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideRadioCommandExecutor(): RadioCommandExecutor = ShizukuRadioCommandExecutor()

    @Provides
    @Singleton
    fun provideConnectivityEngine(
        connectivityMonitor: ConnectivityMonitor,
        radioCommandExecutor: RadioCommandExecutor,
        ownerSwitchesStore: OwnerMasterSwitchesStore,
        shizukuStateManager: ShizukuStateManager,
        eventBus: SynkroEventBus,
    ): ConnectivityEngine = ConnectivityEngine(
        snapshotProvider = { connectivityMonitor.probeCurrentStatus() },
        radioExecutor = radioCommandExecutor,
        ownerSwitches = ownerSwitchesStore,
        shizukuStateManager = shizukuStateManager,
        eventBus = eventBus,
    )

    @Provides
    @Singleton
    fun provideSmsManagerEngine(
        repository: SmsRepository,
        dispatchAdapter: SmsDispatchAdapter,
        ownerSwitchesStore: OwnerMasterSwitchesStore,
        permissionProbe: PermissionProbe,
        eventBus: SynkroEventBus,
        auditLogRepository: AuditLogRepository,
        clock: Clock,
    ): SmsManagerEngine = SmsManagerEngine(
        repository = repository,
        dispatchAdapter = dispatchAdapter,
        ownerSwitches = ownerSwitchesStore,
        permissionProbe = permissionProbe,
        eventBus = eventBus,
        auditLogRepository = auditLogRepository,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideLocationMonitoringEngine(
        locationEngine: LocationEngine,
        configStore: LocationConfigStore,
        historyRepository: LocationHistoryRepository,
        ownerSwitchesStore: OwnerMasterSwitchesStore,
        permissionProbe: PermissionProbe,
        eventBus: SynkroEventBus,
        foregroundServiceController: LocationForegroundServiceController,
        clock: Clock,
    ): LocationMonitoringEngine = LocationMonitoringEngine(
        locationEngine = locationEngine,
        configStore = configStore,
        historyRepository = historyRepository,
        ownerSwitches = ownerSwitchesStore,
        permissionProbe = permissionProbe,
        eventBus = eventBus,
        foregroundServiceController = foregroundServiceController,
        clock = clock,
    ).also { engine ->
        LocationServiceHub.onOwnerPauseRequested = {
            engine.pauseByOwnerNotification()
        }
    }

    @Provides
    @Singleton
    fun provideFileManagerEngine(
        @ApplicationContext context: Context,
        rootProvider: StorageRootProvider,
        ownerSwitchesStore: OwnerMasterSwitchesStore,
        mediaStoreScanner: MediaStoreScanner,
        clock: Clock,
    ): FileManagerEngine = FileManagerEngine(
        rootProvider = rootProvider,
        stagingDir = java.io.File(context.cacheDir, "synkro_uploads"),
        ownerSwitches = ownerSwitchesStore,
        mediaStoreScanner = mediaStoreScanner,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideCommandProcessRunner(): CommandProcessRunner = AndroidCommandProcessRunner()

    @Provides
    @Singleton
    fun provideRemoteCommandEngine(
        processRunner: CommandProcessRunner,
        ownerSwitchesStore: OwnerMasterSwitchesStore,
        shizukuStateManager: ShizukuStateManager,
        eventBus: SynkroEventBus,
        auditLogRepository: AuditLogRepository,
        clock: Clock,
    ): RemoteCommandEngine = RemoteCommandEngine(
        processRunner = processRunner,
        ownerSwitches = ownerSwitchesStore,
        shizukuStateManager = shizukuStateManager,
        eventBus = eventBus,
        auditLogRepository = auditLogRepository,
        clock = clock,
    )

    @Provides
    @Singleton
    fun provideServerDependencies(
        config: SynkroServerConfig,
        pairingService: PairingService,
        tokenService: TokenService,
        challengeService: ChallengeService,
        eventBus: SynkroEventBus,
        wsSessionRegistry: WsSessionRegistry,
        deviceStatusProvider: DeviceStatusProvider,
        capabilitiesProvider: CapabilitiesProvider,
        streamSessionManager: StreamSessionManager,
        notificationsController: NotificationsController,
        batteryController: BatteryController,
        connectivityController: ConnectivityController,
        smsController: SmsController,
        locationController: LocationController,
        filesController: FilesController,
        commandsController: CommandsController,
    ): SynkroServerDependencies = SynkroServerDependencies(
        config = config,
        pairingService = pairingService,
        tokenService = tokenService,
        challengeService = challengeService,
        eventBus = eventBus,
        wsSessionRegistry = wsSessionRegistry,
        deviceStatusProvider = deviceStatusProvider,
        capabilitiesProvider = capabilitiesProvider,
        streamSessionManager = streamSessionManager,
        notificationsController = notificationsController,
        batteryController = batteryController,
        connectivityController = connectivityController,
        smsController = smsController,
        locationController = locationController,
        filesController = filesController,
        commandsController = commandsController,
    )

    @Provides
    @Singleton
    fun provideSynkroHttpServer(
        dependencies: SynkroServerDependencies,
        tlsProvider: TlsCertificateProvider,
    ): SynkroHttpServer = SynkroHttpServer(
        dependencies = dependencies,
        tlsProvider = tlsProvider,
        onTlsHandshakeFailure = { ex ->
            Log.w("SynkroHttpServer", "TLS 1.3 handshake failed: ${ex.message}", ex)
        },
    )

    @Provides
    @Singleton
    fun provideSbspStreamServer(
        tlsProvider: TlsCertificateProvider,
        streamSessionManager: StreamSessionManager,
    ): SbspStreamServer = SbspStreamServer(
        tlsProvider = tlsProvider,
        sessionManager = streamSessionManager,
        bindHost = "0.0.0.0",
        port = ContractConstants.DEFAULT_STREAM_PORT,
        onTlsHandshakeFailure = { ex ->
            Log.w("SbspStreamServer", "SBSP/1 TLS 1.3 handshake failed: ${ex.message}", ex)
        },
    )
}
