package io.github.landwarderer.futon.sync.ui

import android.os.Bundle
import android.text.Editable
import android.view.View
import android.view.ViewGroup.MarginLayoutParams
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.FragmentResultListener
import androidx.lifecycle.lifecycleScope
import androidx.transition.TransitionManager
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.transition.MaterialSharedAxis
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.ui.BaseActivity
import io.github.landwarderer.futon.core.ui.util.DefaultTextWatcher
import io.github.landwarderer.futon.core.util.ext.consumeAllSystemBarsInsets
import io.github.landwarderer.futon.core.util.ext.getDisplayMessage
import io.github.landwarderer.futon.core.util.ext.observe
import io.github.landwarderer.futon.core.util.ext.observeEvent
import io.github.landwarderer.futon.core.util.ext.systemBarsInsets
import io.github.landwarderer.futon.databinding.ActivitySyncAuthBinding

private const val PAGE_EMAIL = 0
private const val PAGE_PASSWORD = 1
private const val SIGN_IN_PASSWORD_MIN_LENGTH = 4
private const val REGISTER_PASSWORD_MIN_LENGTH = 8

@AndroidEntryPoint
class SyncAuthActivity : BaseActivity<ActivitySyncAuthBinding>(), View.OnClickListener, FragmentResultListener,
	DefaultTextWatcher, MaterialButtonToggleGroup.OnButtonCheckedListener {

	private val pageBackCallback = PageBackCallback()
	private val regexEmail = Regex("^[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}$", RegexOption.IGNORE_CASE)
	private val viewModel by viewModels<SyncAuthViewModel>()

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		setContentView(ActivitySyncAuthBinding.inflate(layoutInflater))

		viewBinding.buttonNext.setOnClickListener(this)
		viewBinding.buttonBack.setOnClickListener(this)
		viewBinding.buttonCancel.setOnClickListener(this)
		viewBinding.buttonDone.setOnClickListener(this)
		viewBinding.buttonSettings.setOnClickListener(this)
		viewBinding.buttonCredentialManager.setOnClickListener(this)
		viewBinding.toggleMode.addOnButtonCheckedListener(this)
		viewBinding.editEmail.addTextChangedListener(this)
		viewBinding.editPassword.addTextChangedListener(this)
		viewBinding.editConfirmPassword.addTextChangedListener(this)

		onBackPressedDispatcher.addCallback(pageBackCallback)

		viewModel.onAuthSuccess.observeEvent(this, ::onAuthSuccess)
		viewModel.onError.observeEvent(this, ::onError)
		viewModel.isLoading.observe(this, ::onLoadingStateChanged)
		viewModel.isRegisterMode.observe(this, ::onRegisterModeChanged)
		viewModel.onAccountAlreadyExists.observeEvent(this) {
			onAccountAlreadyExists()
		}

		supportFragmentManager.setFragmentResultListener(SyncHostDialogFragment.REQUEST_KEY, this, this)
		if (savedInstanceState == null) {
			setPage(PAGE_EMAIL)
		} else {
			pageBackCallback.update()
		}
	}

	override fun onApplyWindowInsets(v: View, insets: WindowInsetsCompat): WindowInsetsCompat {
		val barsInsets = insets.systemBarsInsets
		viewBinding.root.updatePadding(top = barsInsets.top)
		viewBinding.dockedToolbarChild.updateLayoutParams<MarginLayoutParams> {
			leftMargin = barsInsets.left
			rightMargin = barsInsets.right
			bottomMargin = barsInsets.bottom
		}
		val basePadding = viewBinding.layoutContent.paddingBottom
		viewBinding.layoutContent.updatePadding(
			left = barsInsets.left + basePadding,
			right = barsInsets.right + basePadding,
		)
		return insets.consumeAllSystemBarsInsets()
	}

	override fun onButtonChecked(group: MaterialButtonToggleGroup, checkedId: Int, isChecked: Boolean) {
		if (isChecked) {
			viewModel.isRegisterMode.value = checkedId == R.id.button_mode_register
		}
	}

	override fun onClick(v: View) {
		when (v.id) {
			R.id.button_cancel -> {
				setResult(RESULT_CANCELED)
				finish()
			}

			R.id.button_next -> {
				setPage(PAGE_PASSWORD)
				viewBinding.editPassword.requestFocus()
			}

			R.id.button_back -> {
				setPage(PAGE_EMAIL)
				viewBinding.editEmail.requestFocus()
			}

			R.id.button_done -> submitAuth()

			R.id.button_settings -> {
				SyncHostDialogFragment.show(supportFragmentManager, viewModel.syncURL.value)
			}

			R.id.button_credential_manager -> {
				lifecycleScope.launch {
					val saved = CredentialUnlockHelper.requestSavedCredential(this@SyncAuthActivity)
					if (saved != null) {
						viewBinding.editEmail.setText(saved.email)
						viewBinding.editPassword.setText(saved.password)
						viewModel.isRegisterMode.value = false
						viewBinding.toggleMode.check(R.id.button_mode_signin)
						viewModel.authenticate(saved.email, saved.password)
					}
				}
			}
		}
	}

	override fun onFragmentResult(requestKey: String, result: Bundle) {
		val syncURL = result.getString(SyncHostDialogFragment.KEY_SYNC_URL) ?: return
		viewModel.syncURL.value = syncURL
	}

	override fun afterTextChanged(s: Editable?) {
		val isLoading = viewModel.isLoading.value
		val isRegister = viewModel.isRegisterMode.value
		val email = viewBinding.editEmail.text?.trim()?.toString()
		val password = viewBinding.editPassword.text?.toString().orEmpty()
		val confirmPassword = viewBinding.editConfirmPassword.text?.toString().orEmpty()

		viewBinding.buttonNext.isEnabled = !isLoading && !email.isNullOrEmpty() && regexEmail.matches(email)

		val minLen = if (isRegister) REGISTER_PASSWORD_MIN_LENGTH else SIGN_IN_PASSWORD_MIN_LENGTH
		val passwordValid = password.length >= minLen
		val confirmValid = !isRegister || password == confirmPassword

		viewBinding.layoutConfirmPassword.error = if (isRegister && confirmPassword.isNotEmpty() && !confirmValid) {
			getString(R.string.sync_passwords_do_not_match)
		} else {
			null
		}
		viewBinding.layoutPassword.error = if (isRegister && password.isNotEmpty() && !passwordValid) {
			getString(R.string.sync_password_too_short_register)
		} else {
			null
		}
		viewBinding.buttonDone.isEnabled = !isLoading && passwordValid && confirmValid
	}

	private fun submitAuth() {
		viewModel.authenticate(
			email = viewBinding.editEmail.text.toString().trim(),
			password = viewBinding.editPassword.text.toString(),
		)
	}

	private fun onRegisterModeChanged(isRegister: Boolean) {
		val onPasswordPage = viewBinding.layoutPassword.isVisible
		viewBinding.layoutConfirmPassword.isVisible = onPasswordPage && isRegister
		viewBinding.buttonCredentialManager.isVisible = !onPasswordPage && !isRegister
		afterTextChanged(null)
	}

	private fun onLoadingStateChanged(isLoading: Boolean) {
		with(viewBinding) {
			progressBar.isInvisible = !isLoading
			editEmail.isEnabled = !isLoading
			editPassword.isEnabled = !isLoading
			editConfirmPassword.isEnabled = !isLoading
			toggleMode.isEnabled = !isLoading
			buttonCredentialManager.isEnabled = !isLoading
		}
		afterTextChanged(null)
		pageBackCallback.update()
	}

	private fun setPage(page: Int) {
		with(viewBinding) {
			val currentPage = if (layoutEmail.isVisible) PAGE_EMAIL else PAGE_PASSWORD
			if (currentPage != page) {
				val transition = MaterialSharedAxis(MaterialSharedAxis.X, page > currentPage)
				TransitionManager.beginDelayedTransition(layoutContent, transition)
			}
			val isRegister = viewModel.isRegisterMode.value
			buttonNext.isVisible = page == PAGE_EMAIL
			buttonBack.isVisible = page == PAGE_PASSWORD
			buttonSettings.isVisible = page == PAGE_EMAIL
			buttonCredentialManager.isVisible = page == PAGE_EMAIL && !isRegister
			buttonDone.isVisible = page == PAGE_PASSWORD
			buttonCancel.isVisible = page == PAGE_EMAIL
			layoutEmail.isVisible = page == PAGE_EMAIL
			layoutPassword.isVisible = page == PAGE_PASSWORD
			layoutConfirmPassword.isVisible = page == PAGE_PASSWORD && isRegister
		}
		pageBackCallback.update()
	}

	private fun onError(error: Throwable) {
		MaterialAlertDialogBuilder(this)
			.setTitle(R.string.error)
			.setMessage(error.getDisplayMessage(resources))
			.setNegativeButton(R.string.close, null)
			.show()
	}

	private fun onAuthSuccess(payload: SyncAuthViewModel.AuthSuccessPayload) {
		lifecycleScope.launch {
			CredentialUnlockHelper.savePasswordCredential(
				activity = this@SyncAuthActivity,
				email = payload.email,
				password = payload.passwordForCredentialSave,
			)
			setResult(RESULT_OK)
			finish()
		}
	}

	private fun onAccountAlreadyExists() {
		Toast.makeText(this, R.string.account_already_exists, Toast.LENGTH_SHORT).show()
		finish()
	}

	private inner class PageBackCallback : OnBackPressedCallback(false) {

		override fun handleOnBackPressed() {
			setPage(PAGE_EMAIL)
			viewBinding.editEmail.requestFocus()
			update()
		}

		fun update() {
			isEnabled = !viewBinding.progressBar.isVisible && viewBinding.layoutPassword.isVisible
		}
	}
}
