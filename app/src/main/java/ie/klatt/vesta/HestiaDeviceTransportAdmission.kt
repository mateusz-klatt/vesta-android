package ie.klatt.vesta

import java.util.concurrent.ConcurrentHashMap

/** Every device bearer this process has used, so a screen still holding a retired one cannot send it. */
internal object HestiaDeviceTransportAdmission {
    private data class Bearer(val origin: HestiaOrigin, val token: String)

    private val known = ConcurrentHashMap<Bearer, HestiaDeviceCredentialStore>()

    class Proof(
        private val coordinator: HestiaDeviceRevocationCoordinator,
        private val admission: HestiaDeviceRevocationCoordinator.Admission,
    ) {
        fun current(): Boolean = admission.admits(coordinator.admission.get())
    }

    fun remember(store: HestiaDeviceCredentialStore, credential: HestiaDeviceCredential) {
        known[Bearer(credential.origin, credential.token)] = store
    }

    /** Checks the bearer on disk before its request goes out. @return null for any other bearer. */
    suspend fun verify(request: HestiaRequest): Proof? {
        val token = request.bearerToken ?: return null
        if (request.path == HestiaDeviceSelfRevokePath) return null
        val store = known[Bearer(request.origin, token)] ?: return null
        return Proof(store.coordinator, store.authorize(request.origin, token))
    }
}
