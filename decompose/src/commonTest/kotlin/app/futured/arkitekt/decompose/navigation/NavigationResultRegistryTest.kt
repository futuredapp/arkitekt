package app.futured.arkitekt.decompose.navigation

import app.futured.arkitekt.decompose.navigation.NavigationResultRegistryTest.Companion.SETTLE_MS
import app.futured.arkitekt.decompose.navigation.NavigationResultRegistryTest.Companion.STRESS_ITERATIONS
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.decompose.router.stack.StackNavigation
import com.arkivanov.decompose.router.stack.bringToFront
import com.arkivanov.decompose.router.stack.childStack
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.essenty.lifecycle.doOnDestroy
import com.arkivanov.essenty.lifecycle.resume
import com.arkivanov.essenty.statekeeper.SerializableContainer
import com.arkivanov.essenty.statekeeper.StateKeeperDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class NavigationResultRegistryTest {
    @Test
    fun `result survives process death`() = runTest {
        // Producer process: send before any collector attaches.
        val producerKeeper = StateKeeperDispatcher()
        val producer = DefaultNavigationResultRegistry(producerKeeper)
        producer.send("k", "hello", String.serializer())

        // Simulate process death: save, serialize/deserialize, restore into a fresh registry.
        val restoredKeeper = StateKeeperDispatcher(roundTrip(producerKeeper.save()))
        val consumer = DefaultNavigationResultRegistry(restoredKeeper)

        val received = consumer.results("k", String.serializer()).first()
        assertEquals("hello", received)
    }

    @Test
    fun `result delivered exactly once across config change in the same process`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val received = mutableListOf<Int>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            registry.results("k", Int.serializer()).collect { received.add(it) }
        }
        runCurrent() // collector attached, pending empty, now collecting live

        registry.send("k", 42, Int.serializer())
        runCurrent()

        assertEquals(listOf(42), received) // exactly once, not also via the durable slot
        job.cancel()
    }

    @Test
    fun `result emitted before the collector attaches is still delivered`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        registry.send("k", "x", String.serializer()) // no collector yet

        val received = registry.results("k", String.serializer()).first()
        assertEquals("x", received)
    }

    @Test
    fun `result is consumed once and not redelivered after a later process death`() = runTest {
        val producerKeeper = StateKeeperDispatcher()
        DefaultNavigationResultRegistry(producerKeeper).send("k", "once", String.serializer())

        // First restore delivers the value (and clears the slot).
        val consumerKeeper = StateKeeperDispatcher(roundTrip(producerKeeper.save()))
        val consumer = DefaultNavigationResultRegistry(consumerKeeper)
        assertEquals("once", consumer.results("k", String.serializer()).first())

        // A second process death after consumption must yield nothing.
        val laterKeeper = StateKeeperDispatcher(roundTrip(consumerKeeper.save()))
        val later = DefaultNavigationResultRegistry(laterKeeper)
        val again = withTimeoutOrNull(TIMEOUT_MS.milliseconds) { later.results("k", String.serializer()).first() }
        assertNull(again)
    }

    @Test
    fun `second concurrent collector on the same key fails once a result is sent`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val received = mutableListOf<String>()
        val first = backgroundScope.launch {
            registry.results("k", String.serializer()).collect { received.add(it) }
        }
        runCurrent() // first collector owns the key

        val errors = mutableListOf<Throwable>()
        backgroundScope.launch {
            registry.results("k", String.serializer()).collectRecordingClash(errors) { received.add("second:$it") }
        }
        runCurrent() // second collector waits for the key
        registry.send("k", "clash", String.serializer())
        runCurrent()

        assertEquals(1, errors.size)
        assertEquals(listOf("clash"), received)

        // Once the first collector is gone, the key is free again.
        first.cancel()
        runCurrent()
        registry.send("k", "ok", String.serializer())
        assertEquals("ok", registry.results("k", String.serializer()).first())
    }

    @Test
    fun `a replacement collector attached during a same-key handover takes over`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val outgoing = backgroundScope.launch {
            registry.results("k", String.serializer()).collect { }
        }
        runCurrent() // outgoing collector active

        // A destination recreated in place attaches its successor's collector on the same main-loop
        // tick on which the outgoing collector is cancelled. The outgoing `finally` has not run yet,
        // so it still holds the key, but it is no longer active and the successor takes it over.
        val received = mutableListOf<String>()
        val successor = backgroundScope.launch {
            registry.results("k", String.serializer()).collect { received.add(it) }
        }
        outgoing.cancel()
        runCurrent()

        registry.send("k", "handover", String.serializer())
        runCurrent()

        assertEquals(listOf("handover"), received)
        successor.cancel()
    }

    @Test
    fun `an eagerly started successor attached before the outgoing holder is cancelled takes over`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val outgoing = backgroundScope.launch {
            registry.results("k", String.serializer()).collect { }
        }
        runCurrent() // outgoing collector active

        // Decompose creates the new child before destroying the old one, so an eager successor
        // attaches while the outgoing holder is still active.
        val received = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            registry.results("k", String.serializer()).collectRecordingClash(errors) { received.add(it) }
        }
        outgoing.cancel()
        runCurrent()

        registry.send("k", "handover", String.serializer())
        runCurrent()

        assertEquals(emptyList(), errors)
        assertEquals(listOf("handover"), received)
    }

    @Test
    fun `decompose in-place recreation hands the key over to an eager successor`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val events = mutableListOf<String>()
        val received = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val navigation = StackNavigation<Home>()
        val rootLifecycle = LifecycleRegistry()
        DefaultComponentContext(rootLifecycle).childStack(
            source = navigation,
            serializer = null,
            initialConfiguration = Home(seed = 1),
            handleBackButton = false,
        ) { config, context ->
            val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
            events.add("create ${config.seed}")
            context.lifecycle.doOnDestroy {
                events.add("destroy ${config.seed}")
                scope.cancel()
            }
            scope.launch {
                registry.results("k", String.serializer()).collectRecordingClash(errors) { received.add("${config.seed}:$it") }
            }
            config
        }
        rootLifecycle.resume()

        // A reseeded configuration of the same class replaces the existing destination in place.
        navigation.bringToFront(Home(seed = 2))
        runCurrent()

        // Verified Decompose behavior: the successor is created before the outgoing child is destroyed.
        assertEquals(listOf("create 1", "create 2", "destroy 1"), events)
        assertEquals(emptyList(), errors)

        registry.send("k", "r", String.serializer())
        runCurrent()
        assertEquals(listOf("2:r"), received)
        rootLifecycle.destroy()
    }

    @Test
    fun `a result racing a handover is delivered to the successor`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val outgoing = backgroundScope.launch {
            registry.results("k", String.serializer()).collect { }
        }
        runCurrent()

        // The outgoing collector is resumed with the value but has not run yet when it is cancelled.
        registry.send("k", "raced", String.serializer())
        outgoing.cancel()
        val received = mutableListOf<String>()
        backgroundScope.launch {
            registry.results("k", String.serializer()).collect { received.add(it) }
        }
        runCurrent()

        assertEquals(listOf("raced"), received)
    }

    @Test
    fun `a result whose collector is cancelled mid-handling is redelivered to the successor`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val outgoing = backgroundScope.launch {
            registry.results("k", String.serializer()).collect { awaitCancellation() }
        }
        runCurrent()
        registry.send("k", "v", String.serializer())
        runCurrent() // outgoing is now suspended inside its handler for "v"

        outgoing.cancel()
        val received = mutableListOf<String>()
        backgroundScope.launch {
            registry.results("k", String.serializer()).collect { received.add(it) }
        }
        runCurrent()

        assertEquals(listOf("v"), received)
    }

    @Test
    fun `an eager successor attached before a mid-handling cancellation still gets the result`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val outgoing = backgroundScope.launch {
            registry.results("k", String.serializer()).collect { awaitCancellation() }
        }
        runCurrent()
        registry.send("k", "v", String.serializer())
        runCurrent()

        outgoing.cancel() // its handler unwinds only once dispatched, after the successor attached
        val received = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            registry.results("k", String.serializer()).collect { received.add(it) }
        }
        runCurrent()

        assertEquals(listOf("v"), received)
    }

    @Test
    fun `after a handover a third concurrent collector is still rejected`() = runTest {
        val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
        val outgoing = backgroundScope.launch {
            registry.results("k", String.serializer()).collect { }
        }
        runCurrent()
        val received = mutableListOf<String>()
        backgroundScope.launch {
            registry.results("k", String.serializer()).collect { received.add(it) }
        }
        outgoing.cancel()
        runCurrent() // successor owns the key; the outgoing `finally` must not evict it

        val errors = mutableListOf<Throwable>()
        backgroundScope.launch {
            registry.results("k", String.serializer()).collectRecordingClash(errors) { received.add("third:$it") }
        }
        runCurrent()
        registry.send("k", "r", String.serializer())
        runCurrent()

        assertEquals(1, errors.size)
        assertEquals(listOf("r"), received)
    }

    @OptIn(ExperimentalAtomicApi::class)
    @Test
    fun `collectors racing on different threads never both own a key`() = runTest {
        withContext(Dispatchers.Default) {
            repeat(STRESS_ITERATIONS) { iteration ->
                val registry = DefaultNavigationResultRegistry(StateKeeperDispatcher())
                val ready = AtomicInt(0)
                val received = AtomicInt(0)
                val jobs = List(2) {
                    launch {
                        ready.incrementAndFetch()
                        while (ready.load() < 2) { /* spin so both claims start at the same instant */ }
                        registry.results("k", String.serializer())
                            .collectRecordingClash(mutableListOf()) { received.incrementAndFetch() }
                    }
                }
                delay(SETTLE_MS.milliseconds)
                registry.send("k", "r", String.serializer())
                delay(SETTLE_MS.milliseconds)
                jobs.forEach { it.cancel() }
                assertTrue(received.load() <= 1, "both collectors received the result in iteration $iteration")
            }
        }
    }

    @Test
    fun `typed key round-trips inside a navigation config`() {
        val config = PickerConfig(ResultKey("home.picker"))

        val restored = Json.decodeFromString(
            PickerConfig.serializer(),
            Json.encodeToString(PickerConfig.serializer(), config),
        )

        assertEquals("home.picker", restored.resultKey.name)
        // The serializer is recovered from the config's compile-time type argument, so the restored
        // key can still (de)serialize values without the caller restating the type.
        assertEquals("v", restored.resultKey.serializer.let { ser -> Json.decodeFromString(ser, "\"v\"") })
    }

    @Test
    fun `config embedding a typed key stays comparable by value across a round-trip`() {
        val config = PickerConfig(ResultKey("home.picker"))

        val restored = Json.decodeFromString(
            PickerConfig.serializer(),
            Json.encodeToString(PickerConfig.serializer(), config),
        )

        // Decompose compares configurations by value; name-based ResultKey equality must preserve that.
        assertEquals(config, restored)
    }

    private data class Home(val seed: Int)

    /** Collects, recording a key-clash [IllegalStateException] instead of failing the coroutine. */
    private suspend fun <T> Flow<T>.collectRecordingClash(errors: MutableList<Throwable>, action: (T) -> Unit) =
        try {
            collect { action(it) }
        } catch (e: IllegalStateException) {
            if (e is CancellationException) throw e
            errors.add(e)
        }

    @Serializable
    private data class PickerConfig(val resultKey: ResultKey<String>)

    private companion object {
        private const val TIMEOUT_MS = 100L
        private const val STRESS_ITERATIONS = 300
        private const val SETTLE_MS = 5L

        /** Forces a real serialization round-trip, mimicking what the OS does on process death. */
        private fun roundTrip(container: SerializableContainer): SerializableContainer =
            Json.decodeFromString(
                SerializableContainer.serializer(),
                Json.encodeToString(SerializableContainer.serializer(), container),
            )
    }
}
