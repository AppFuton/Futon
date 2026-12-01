package io.github.landwarderer.futon.sync.ui

import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.landwarderer.futon.core.ui.BaseViewModel
import io.github.landwarderer.futon.core.util.ext.MutableEventFlow
import io.github.landwarderer.futon.core.util.ext.call
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import io.github.landwarderer.futon.sync.domain.SyncAccountRepository
import io.github.landwarderer.futon.sync.domain.SyncController
import javax.inject.Inject

@HiltViewModel
class SyncAuthViewModel @Inject constructor(
	private val accountRepository: SyncAccountRepository,
	private val vaultKeyStore: VaultKeyStore,
	private val syncController: SyncController,
) : BaseViewModel() {

	val onAccountAlreadyExists = MutableEventFlow<Unit>()
	val onAuthSuccess = MutableEventFlow<AuthSuccessPayload>()
	val syncURL = MutableStateFlow(vaultKeyStore.syncUrl)
	val isRegisterMode = MutableStateFlow(false)

	data class AuthSuccessPayload(
		val email: String,
		val passwordForCredentialSave: String,
	)

	init {
		if (vaultKeyStore.isSignedIn()) {
			onAccountAlreadyExists.call(Unit)
		}
	}

	fun authenticate(email: String, password: String) {
		val urlValue = syncURL.value
		val register = isRegisterMode.value
		launchLoadingJob(Dispatchers.IO) {
			val chars = password.toCharArray()
			try {
				if (register) {
					accountRepository.register(urlValue, email, chars)
				} else {
					accountRepository.login(urlValue, email, chars)
				}
			} finally {
				chars.fill('\u0000')
			}
			syncController.onSignedIn()
			onAuthSuccess.call(AuthSuccessPayload(email = email.trim(), passwordForCredentialSave = password))
		}
	}
}
