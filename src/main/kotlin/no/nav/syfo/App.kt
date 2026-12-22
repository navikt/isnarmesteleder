package no.nav.syfo

import com.typesafe.config.ConfigFactory
import io.ktor.server.application.*
import io.ktor.server.config.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import no.nav.syfo.application.ApplicationState
import no.nav.syfo.application.Environment
import no.nav.syfo.application.api.apiModule
import no.nav.syfo.application.cache.ValkeyStore
import no.nav.syfo.application.database.applicationDatabase
import no.nav.syfo.application.database.databaseModule
import no.nav.syfo.client.azuread.AzureAdClient
import no.nav.syfo.client.ereg.EregClient
import no.nav.syfo.client.pdl.PdlClient
import no.nav.syfo.client.veiledertilgang.VeilederTilgangskontrollClient
import no.nav.syfo.client.wellknown.getWellKnown
import no.nav.syfo.narmestelederrelasjon.NarmesteLederRelasjonService
import no.nav.syfo.narmestelederrelasjon.kafka.launchKafkaTask
import org.slf4j.LoggerFactory
import redis.clients.jedis.ConnectionPoolConfig
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.RedisClient
import redis.clients.jedis.SslOptions

const val applicationPort = 8080

fun main() {
    val applicationState = ApplicationState()
    val environment = Environment()
    val valkeyConfig = environment.valkeyConfig
    val jedisClientConfig = DefaultJedisClientConfig.builder()
        .user(valkeyConfig.valkeyUsername)
        .password(valkeyConfig.valkeyPassword)
        .database(valkeyConfig.valkeyDB)
        .apply {
            if (valkeyConfig.ssl) {
                sslOptions(SslOptions.defaults())
            }
        }
        .build()
    val cache = ValkeyStore(
        RedisClient.builder()
            .hostAndPort(HostAndPort(valkeyConfig.host, valkeyConfig.port))
            .clientConfig(jedisClientConfig)
            .poolConfig(ConnectionPoolConfig())
            .build(),
    )

    val azureAdClient = AzureAdClient(
        azureEnviroment = environment.azure,
        valkeyStore = cache,
    )
    val eregClient = EregClient(
        clientEnvironment = environment.clients.ereg,
        valkeyStore = cache,
    )
    val pdlClient = PdlClient(
        azureAdClient = azureAdClient,
        clientEnvironment = environment.clients.pdl,
        valkeyStore = cache,
    )
    val veilederTilgangskontrollClient = VeilederTilgangskontrollClient(
        azureAdClient = azureAdClient,
        clientEnvironment = environment.clients.tilgangskontroll,
    )

    val applicationEngineEnvironment = applicationEnvironment {
        log = LoggerFactory.getLogger("ktor.application")
        config = HoconApplicationConfig(ConfigFactory.load())
    }
    val server = embeddedServer(
        factory = Netty,
        environment = applicationEngineEnvironment,
        configure = {
            connector {
                port = applicationPort
            }
            connectionGroupSize = 8
            workerGroupSize = 8
            callGroupSize = 16
        },
        module = {
            val wellKnownInternalAzureAD = getWellKnown(
                wellKnownUrl = environment.azure.appWellKnownUrl
            )

            val wellKnownSelvbetjening = getWellKnown(
                wellKnownUrl = environment.tokenx.tokenxWellKnownUrl
            )
            databaseModule(
                databaseEnvironment = environment.database,
            )
            val narmesteLederRelasjonService = NarmesteLederRelasjonService(
                database = applicationDatabase,
                pdlClient = pdlClient,
                eregClient = eregClient
            )
            apiModule(
                applicationState = applicationState,
                database = applicationDatabase,
                environment = environment,
                wellKnownInternalAzureAD = wellKnownInternalAzureAD,
                wellKnownSelvbetjening = wellKnownSelvbetjening,
                veilederTilgangskontrollClient = veilederTilgangskontrollClient,
                narmesteLederRelasjonService = narmesteLederRelasjonService,
            )
            monitor.subscribe(ApplicationStarted) { application ->
                applicationState.ready = true
                application.environment.log.info("Application is ready, running Java VM ${Runtime.version()}")
                launchKafkaTask(
                    applicationState = applicationState,
                    kafkaEnvironment = environment.kafka,
                    database = applicationDatabase,
                )
            }
            monitor.subscribe(ApplicationStopPreparing) {
                applicationState.ready = false
            }
        }
    )

    server.start(wait = true)
}
