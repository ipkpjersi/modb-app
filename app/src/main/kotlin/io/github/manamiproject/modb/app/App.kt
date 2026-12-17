package io.github.manamiproject.modb.app

import io.github.manamiproject.AnimenewsnetworkConfig
import io.github.manamiproject.modb.anidb.AnidbConfig
import io.github.manamiproject.modb.anilist.AnilistConfig
import io.github.manamiproject.modb.animeplanet.AnimePlanetConfig
import io.github.manamiproject.modb.anisearch.AnisearchConfig
import io.github.manamiproject.modb.anisearch.AnisearchRelationsConfig
import io.github.manamiproject.modb.app.cli.MetaDataProviderSelection
import io.github.manamiproject.modb.app.config.AppConfig
import io.github.manamiproject.modb.app.config.Config
import io.github.manamiproject.modb.app.config.SelectedProvidersConfig
import io.github.manamiproject.modb.app.convfiles.DefaultRawFileConversionService
import io.github.manamiproject.modb.app.crawlers.Crawler
import io.github.manamiproject.modb.app.crawlers.anidb.AnidbCrawler
import io.github.manamiproject.modb.app.crawlers.anilist.AnilistCrawler
import io.github.manamiproject.modb.app.crawlers.animenewsnetwork.AnimenewsnetworkCrawler
import io.github.manamiproject.modb.app.crawlers.animeplanet.AnimePlanetCrawler
import io.github.manamiproject.modb.app.crawlers.anisearch.AnisearchCrawler
import io.github.manamiproject.modb.app.crawlers.kitsu.KitsuCrawler
import io.github.manamiproject.modb.app.crawlers.livechart.LivechartCrawler
import io.github.manamiproject.modb.app.crawlers.myanimelist.MyanimelistCrawler
import io.github.manamiproject.modb.app.crawlers.simkl.SimklCrawler
import io.github.manamiproject.modb.app.downloadcontrolstate.DefaultDownloadControlStateAccessor
import io.github.manamiproject.modb.app.downloadcontrolstate.DefaultDownloadControlStateUpdater
import io.github.manamiproject.modb.app.extensions.alertDeletedAnimeByTitle
import io.github.manamiproject.modb.app.fluentapi.*
import io.github.manamiproject.modb.app.network.CommercialProxyConfig
import io.github.manamiproject.modb.app.network.LinuxNetworkController
import io.github.manamiproject.modb.app.network.checkCommercialProxy
import io.github.manamiproject.modb.app.network.checkTunnel
import io.github.manamiproject.modb.app.network.destroyFlaresolverrSessions
import io.github.manamiproject.modb.app.network.startFlaresolverr
import io.github.manamiproject.modb.app.network.stopFlaresolverr
import io.github.manamiproject.modb.app.postprocessors.*
import io.github.manamiproject.modb.core.config.Hostname
import io.github.manamiproject.modb.core.config.MetaDataProviderConfig
import io.github.manamiproject.modb.core.coroutines.CoroutineManager.runCoroutine
import io.github.manamiproject.modb.core.coroutines.ModbDispatchers.LIMITED_NETWORK
import io.github.manamiproject.modb.core.coverage.KoverIgnore
import io.github.manamiproject.modb.core.extensions.EMPTY
import io.github.manamiproject.modb.kitsu.KitsuConfig
import io.github.manamiproject.modb.livechart.LivechartConfig
import io.github.manamiproject.modb.myanimelist.MyanimelistConfig
import io.github.manamiproject.modb.simkl.SimklConfig
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JOptionPane.*
import javax.swing.JPasswordField
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

@KoverIgnore
fun main(args: Array<String>) {
    // Resolve provider selection (--only/--skip) before any sudo prompt or crawler starts, so a bad flag or an
    // unknown provider name fails fast with usage instead of after prompting for a password.
    val deactivatedProviders = try {
        MetaDataProviderSelection().deactivatedProvidersForRun(args)
    } catch (e: IllegalArgumentException) {
        System.err.println(e.message)
        System.err.println(MetaDataProviderSelection.USAGE)
        exitProcess(1)
    }

    runCoroutine {
        run(deactivatedProviders)
    }
}

@KoverIgnore
private suspend fun run(deactivatedProviders: Set<Hostname>) {
    // CLI selection overrides config.toml's 'deactivatedMetaDataProviders' for this run. The decorator feeds the
    // same set to both consumers: the crawler filter below and DownloadControlStateWeeksValidationPostProcessor.
    // Provider(s) turned off because the commercial proxy is off or not yet configured are folded into the
    // run's deactivated set here, so they neither crawl (avoiding a ban on a provider that needs the pool) nor
    // trip DownloadControlStateWeeksValidationPostProcessor.
    // The same applies to anilist as long as the use of its API is not activated.
    val deactivatedAnilist = if (AppConfig.instance.anilistApiEnabled()) emptySet() else setOf(AnilistConfig.hostname())

    if (deactivatedAnilist.isNotEmpty()) {
        println("Skipping anilist.co, because 'modb.app.anilistApiEnabled' is not set to true. Existing data is kept.")
    }

    val appConfig: Config = SelectedProvidersConfig(
        AppConfig.instance,
        deactivatedProviders + AppConfig.instance.deactivatedCommercialMetaDataProviders() + deactivatedAnilist,
    )

    // Provider(s) which are IP-banned on this host's datacenter range only work through the reverse SSH tunnel.
    // Verified before the password prompt and before FlareSolverr is started, so a missing tunnel costs
    // nothing, and before any crawler runs, so it can never fall back to the banned direct path unnoticed.
    checkTunnel(appConfig = appConfig)

    // Validate the commercial rotating-proxy config up front (does nothing while disabled), so a misconfigured
    // run aborts before the password prompt rather than after the crawlers have started.
    checkCommercialProxy(appConfig = appConfig)

    // Skip the interactive prompt when sudo already allows the IPv6 address commands without a password (a
    // NOPASSWD sudoers rule for 'ip -6 addr'), so an unattended run, e.g. started from cron, does not block on
    // it. An empty password is fine then: the command runner pipes it into 'sudo -S', which ignores it.
    val networkController = LinuxNetworkController.instance
    networkController.sudoPasswordValue = if (isPasswordlessSudoAvailable()) {
        println("Passwordless sudo is available for 'ip -6 addr', skipping the sudo password prompt.")
        EMPTY
    } else {
        passwordPrompt()
    }

    // Set once the run reaches its end, so the hook below can tell a finished run from a Ctrl+C or a crash.
    val completedNormally = AtomicBoolean(false)

    Runtime.getRuntime().addShutdownHook(Thread {
        if (!completedNormally.get()) {
            // println rather than the logger: logback installs its own shutdown hook, and if it has already
            // run then log statements from here silently go nowhere. This message has to be seen, because it
            // is what tells you the IPv6 restore is underway and that killing the process now would skip it.
            println("\nGracefully shutting down. Restoring the network configuration, do not kill this process.")
        }
        networkController.restore()
    })
    val flaresolverrContainerId = startFlaresolverr()

    // A dedicated second FlareSolverr container for commercially-proxied provider(s) (anidb), so its heavy crawl
    // runs on a separate browser in parallel with the tunneled provider(s) instead of serializing behind them.
    // Started only when enabled; startFlaresolverr reuses an already-running container matched by this port.
    val commercialFlaresolverrContainerId = if (CommercialProxyConfig.instance.enabled) {
        startFlaresolverr { port = CommercialProxyConfig.instance.flaresolverrPort }
    } else {
        EMPTY
    }

    val rawFileConversionService = DefaultRawFileConversionService.instance
    rawFileConversionService.start()

    // Which metadata provider are deactivated is defined by 'deactivatedMetaDataProviders' in config.toml, so a
    // provider can be switched off without a rebuild. Crawlers are created lazily to keep a deactivated provider
    // from being instantiated at all.
    withContext(LIMITED_NETWORK) {
        listOf<Pair<MetaDataProviderConfig, () -> Crawler>>(
            AnidbConfig to { AnidbCrawler.instance },
            AnilistConfig to { AnilistCrawler.instance },
            AnimePlanetConfig to { AnimePlanetCrawler.instance },
            AnimenewsnetworkConfig to { AnimenewsnetworkCrawler.instance },
            AnisearchConfig to { AnisearchCrawler(metaDataProviderConfig = AnisearchConfig) },
            AnisearchRelationsConfig to { AnisearchCrawler(metaDataProviderConfig = AnisearchRelationsConfig) },
            KitsuConfig to { KitsuCrawler.instance },
            LivechartConfig to { LivechartCrawler.instance },
            MyanimelistConfig to { MyanimelistCrawler.instance },
            SimklConfig to { SimklCrawler.instance },
        ).filterNot { (metaDataProviderConfig, _) -> appConfig.isDeactivated(metaDataProviderConfig) }
            .map { (_, crawler) -> launch { crawler().start() } }
            .joinAll()
    }

    rawFileConversionService.waitForAllRawFilesToBeConverted()
    rawFileConversionService.shutdown()

    // Before stopping the container, since destroying a session is itself a request to it. A crashed run
    // leaks its sessions instead; they die with the container whenever it is next restarted.
    destroyFlaresolverrSessions()
    stopFlaresolverr(flaresolverrContainerId)
    stopFlaresolverr(commercialFlaresolverrContainerId)

    DefaultDownloadControlStateUpdater.instance.updateAll()
    DefaultDownloadControlStateAccessor.instance.allAnime()
        .alertDeletedAnimeByTitle()
        .mergeAnime()
        .removeUnknownEntriesFromRelatedAnime()
        .addAnimeCountdown()
        .transformToDatasetEntries()
        .saveToDataset()
        .updateStatistics()

    listOf(
        NoLockFilesLeftValidationPostProcessor.instance,
        DownloadControlStateWeeksValidationPostProcessor(appConfig = appConfig),
        StudiosAndProducersExtractionChecker.instance,
        DuplicatesValidationPostProcessor.instance,
        ZstandardFilesForDeadEntriesCreatorPostProcessor.instance,
        DeadEntriesValidationPostProcessor.instance,
        SourcesConsistencyValidationPostProcessor.instance,
        NumberOfEntriesValidationPostProcessor.instance,
        FileSizePlausibilityValidationPostProcessor.instance,
        DeleteOldDownloadDirectoriesPostProcessor.instance,
        ReleaseInfoFileCreatorPostProcessor.instance
    ).forEach { it.process() }

    // The shutdown hook still restores the network, it just stays quiet about it now that this was a
    // completed run rather than an interruption.
    completedNormally.set(true)
}

/**
 * Checks whether sudo runs the IPv6 address commands without asking for a password. 'sudo -n' fails instead of
 * prompting, so this never blocks. Any failure, including a missing sudo or a timeout, counts as unavailable,
 * which falls back to the interactive prompt.
 */
@KoverIgnore
private fun isPasswordlessSudoAvailable(): Boolean {
    return try {
        val process = ProcessBuilder("sudo", "-n", "ip", "-6", "addr", "show")
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()

        if (!process.waitFor(PASSWORDLESS_SUDO_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return false
        }

        process.exitValue() == 0
    } catch (_: Exception) {
        false
    }
}

private const val PASSWORDLESS_SUDO_CHECK_TIMEOUT_SECONDS = 10L

@KoverIgnore
private fun passwordPrompt(): String {
    val console = System.console()
    if (console != null) {
        return String(console.readPassword("sudo password:"))
    }

    return try {
        var ret = EMPTY
        SwingUtilities.invokeAndWait {
            val passwordField = JPasswordField()
            val options = arrayOf<Any>("OK", "Cancel")
            val option = showOptionDialog(
                null,
                passwordField,
                "sudo password:",
                NO_OPTION, PLAIN_MESSAGE,
                null,
                options,
                options[0],
            )
            when (option) {
                0 -> {
                    val passwordArray = passwordField.password
                    ret = String(passwordArray)
                }
                else -> exitProcess(0)
            }
        }
        ret
    } catch (_: Exception) {
        println("sudo password:")
        readlnOrNull() ?: EMPTY
    }
}