package io.github.zvensmoluya.vortexcue.ui.synctext

import io.github.zvensmoluya.vortexcue.synctext.AsrProfile
import io.github.zvensmoluya.vortexcue.synctext.OpenRouterProviderOption
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AsrProviderDiscoveryTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val requests = mutableListOf<Continuation<List<OpenRouterProviderOption>>>()
    private val discovery = AsrProviderDiscovery(scope) {
        // A cancelled transport can still deliver a response.
        suspendCoroutine { requests += it }
    }
    private val model = AsrProfile.OpenRouterVoxtralSmall31V1
    private val providers = listOf(OpenRouterProviderOption("example", "Example"))

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun staleSuccessAndFailureCannotReplaceTheLatestRequestEvenForTheSameModel() {
        assertNull(discovery.state.value)
        discovery.discover(model)
        discovery.discover(model)
        assertEquals(1, requests.size)
        discovery.discover(AsrProfile.OpenRouterScribeV3V1)
        discovery.discover(model)
        requests[0].resume(emptyList())
        assertEquals(AsrProviderList(model, loading = true), discovery.state.value)
        requests[2].resume(providers)
        requests[1].resumeWithException(IOException())
        assertEquals(AsrProviderList(model, providers), discovery.state.value)
    }

    @Test
    fun reopeningThePickerRetriesFailedDiscoveryAndRefreshesPreviousOptions() {
        discovery.discover(model)
        requests.single().resumeWithException(IOException("private error"))
        assertEquals(AsrProviderList(model, error = "无法获取这个模型的提供商"), discovery.state.value)
        discovery.discover(model)
        requests.last().resume(providers)
        assertEquals(AsrProviderList(model, providers), discovery.state.value)
        discovery.discover(model)
        assertEquals(AsrProviderList(model, loading = true), discovery.state.value)
        requests.last().resume(emptyList())
        assertEquals(AsrProviderList(model), discovery.state.value)
    }
}
