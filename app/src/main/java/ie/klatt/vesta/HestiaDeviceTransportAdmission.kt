package ie.klatt.vesta

import java.util.concurrent.ConcurrentHashMap

/** Device bearers remembered in this process, including credentials held by already-open screens. */
internal object HestiaDeviceTransportAdmission {
    private data class Bearer(val origin: HestiaOrigin, val token: String)
    private val known = ConcurrentHashMap<Bearer, HestiaDeviceCredentialStore>()

    class Proof(
        private val store: HestiaDeviceCredentialStore,
        private val admission: HestiaDeviceRevocationCoordinator.Admission,
    ) {
        fun current(): Boolean = store.coordinator.admission.get() == admission
    }

    fun remember(store: HestiaDeviceCredentialStore, credential: HestiaDeviceCredential) {
        known[Bearer(credential.origin, credential.token)] = store
    }

    suspend fun verify(request: HestiaRequest): Proof? {
        val token = request.bearerToken ?: return null
        if (request.path == HestiaDeviceSelfRevokePath) return null
        val store = known[Bearer(request.origin, token)] ?: return null
        val admission = store.authorize(request.origin, token) ?: throw HestiaFailure(HestiaFailureKind.Forbidden)
        return Proof(store, admission)
    }
}
