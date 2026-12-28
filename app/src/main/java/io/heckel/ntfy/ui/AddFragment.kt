package io.heckel.ntfy.ui

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.heckel.ntfy.BuildConfig
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.User
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.util.CertUtil
import io.heckel.ntfy.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import androidx.core.view.isVisible
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class AddFragment : DialogFragment(), TrustedCertificateFragment.TrustedCertificateListener {
    private lateinit var repository: Repository
    private lateinit var api: ApiService
    private lateinit var subscribeListener: SubscribeListener
    private lateinit var appBaseUrl: String
    private var defaultBaseUrl: String? = null
    private var subscriptionServerChoice = SubscriptionServerChoice(emptyList())
    private var subscribeValidationJob: Job? = null

    // Continue subscribing even if the permission was denied; servers that are not on the local network work without it
    private val localNetworkPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        checkReadAndMaybeShowLogin(getBaseUrl(), subscribeTopicText.text.toString())
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var actionMenuItem: MenuItem
    private lateinit var subscribeView: View
    private lateinit var loginView: View

    // Subscribe page
    private lateinit var subscribeTopicText: TextInputEditText
    private lateinit var subscribeBaseUrlLayout: TextInputLayout
    private lateinit var subscribeBaseUrlText: AutoCompleteTextView
    private lateinit var subscribeUseAnotherServerCheckbox: CheckBox
    private lateinit var subscribeUseAnotherServerDescription: TextView
    private lateinit var subscribeInstantDeliveryBox: View
    private lateinit var subscribeInstantDeliveryCheckbox: CheckBox
    private lateinit var subscribeInstantDeliveryDescription: View
    private lateinit var subscribeForegroundDescription: TextView
    private lateinit var subscribeProgress: ProgressBar
    private lateinit var subscribeErrorText: TextView
    private lateinit var subscribeErrorTextImage: View

    // Login page
    private lateinit var loginUsernameText: TextInputEditText
    private lateinit var loginAuthType: RadioGroup
    private lateinit var loginUsernameLayout: TextInputLayout
    private lateinit var loginPasswordLayout: TextInputLayout
    private lateinit var loginTokenLayout: TextInputLayout
    private lateinit var loginTokenText: TextInputEditText
    private lateinit var loginPasswordText: TextInputEditText
    private lateinit var loginProgress: ProgressBar
    private lateinit var loginErrorText: TextView
    private lateinit var loginErrorTextImage: View

    interface SubscribeListener {
        fun onSubscribe(topic: String, baseUrl: String, instant: Boolean)
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        subscribeListener = activity as SubscribeListener
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        if (activity == null) {
            throw IllegalStateException("Activity cannot be null")
        }

        // Dependencies (Fragments need a default constructor)
        repository = Repository.getInstance(requireActivity())
        api = ApiService(requireContext())
        appBaseUrl = getString(R.string.app_base_url)
        defaultBaseUrl = repository.getDefaultBaseUrl()

        // Build root view
        val view = requireActivity().layoutInflater.inflate(R.layout.fragment_add_dialog, null)

        // Setup toolbar
        toolbar = view.findViewById(R.id.add_dialog_toolbar)
        toolbar.setNavigationOnClickListener {
            dismiss()
        }
        toolbar.setOnMenuItemClickListener { menuItem ->
            if (menuItem.itemId == R.id.add_dialog_action_button) {
                onActionButtonClick()
                true
            } else {
                false
            }
        }
        actionMenuItem = toolbar.menu.findItem(R.id.add_dialog_action_button)

        // Main "pages"
        subscribeView = view.findViewById(R.id.add_dialog_subscribe_view)
        subscribeView.visibility = View.VISIBLE
        loginView = view.findViewById(R.id.add_dialog_login_view)
        loginView.visibility = View.GONE

        // Fields for "subscribe page"
        subscribeTopicText = view.findViewById(R.id.add_dialog_subscribe_topic_text)
        subscribeBaseUrlLayout = view.findViewById(R.id.add_dialog_subscribe_base_url_layout)
        subscribeBaseUrlLayout.background = view.background
        subscribeBaseUrlLayout.makeEndIconSmaller(resources) // Hack!
        subscribeBaseUrlText = view.findViewById(R.id.add_dialog_subscribe_base_url_text)
        subscribeBaseUrlText.background = view.background
        subscribeBaseUrlText.hint = defaultBaseUrl ?: appBaseUrl
        subscribeInstantDeliveryBox = view.findViewById(R.id.add_dialog_subscribe_instant_delivery_box)
        subscribeInstantDeliveryCheckbox = view.findViewById(R.id.add_dialog_subscribe_instant_delivery_checkbox)
        subscribeInstantDeliveryDescription = view.findViewById(R.id.add_dialog_subscribe_instant_delivery_description)
        subscribeUseAnotherServerCheckbox = view.findViewById(R.id.add_dialog_subscribe_use_another_server_checkbox)
        subscribeUseAnotherServerDescription = view.findViewById(R.id.add_dialog_subscribe_use_another_server_description)
        subscribeForegroundDescription = view.findViewById(R.id.add_dialog_subscribe_foreground_description)
        subscribeProgress = view.findViewById(R.id.add_dialog_subscribe_progress)
        subscribeErrorText = view.findViewById(R.id.add_dialog_subscribe_error_text)
        subscribeErrorText.visibility = View.GONE
        subscribeErrorTextImage = view.findViewById(R.id.add_dialog_subscribe_error_text_image)
        subscribeErrorTextImage.visibility = View.GONE

        // Fields for "login page"
        loginUsernameText = view.findViewById(R.id.add_dialog_login_username)
        loginPasswordText = view.findViewById(R.id.add_dialog_login_password)
        loginAuthType = view.findViewById(R.id.add_dialog_login_auth_type)
        loginUsernameLayout = view.findViewById(R.id.add_dialog_login_username_layout)
        loginPasswordLayout = view.findViewById(R.id.add_dialog_login_password_layout)
        loginTokenLayout = view.findViewById(R.id.add_dialog_login_token_layout)
        loginTokenText = view.findViewById(R.id.add_dialog_login_token)
        loginProgress = view.findViewById(R.id.add_dialog_login_progress)
        loginErrorText = view.findViewById(R.id.add_dialog_login_error_text)
        loginErrorTextImage = view.findViewById(R.id.add_dialog_login_error_text_image)

        // Set foreground description text
        subscribeForegroundDescription.text = getString(R.string.add_dialog_foreground_description, shortUrl(appBaseUrl))

        // Show/hide based on flavor (faster shortcut for validateInputSubscribeView, which can only run onShow)
        if (!BuildConfig.FIREBASE_AVAILABLE) {
            subscribeInstantDeliveryBox.visibility = View.GONE
        }

        // В списке отображаются публичные адреса всех сохранённых профилей.
        lifecycleScope.launch(Dispatchers.IO) {
            val profiles = repository.getServerProfiles()
            val choices = SubscriptionServerChoice(profiles)
            val defaultCanonical = repository.getCanonicalBaseUrl(defaultBaseUrl ?: appBaseUrl)
            val defaultPublicUrl = profiles.firstOrNull { it.canonicalBaseUrl == defaultCanonical }?.publicBaseUrl
            val activity = activity ?: return@launch // Диалог уже мог быть закрыт.
            activity.runOnUiThread {
                // Единственный пункт заполняет поле и вызывает слушателей уже при инициализации.
                subscriptionServerChoice = choices
                subscribeBaseUrlText.hint = defaultPublicUrl ?: defaultBaseUrl ?: appBaseUrl
                initBaseUrlDropdown(choices.labels, subscribeBaseUrlText, subscribeBaseUrlLayout)
            }
        }

        // Subscribe view validation
        val subscribeTextWatcher = AfterChangedTextWatcher {
            validateInputSubscribeView()
        }
        subscribeTopicText.addTextChangedListener(subscribeTextWatcher)
        subscribeBaseUrlText.addTextChangedListener(subscribeTextWatcher)
        subscribeInstantDeliveryCheckbox.setOnCheckedChangeListener { _, _ ->
            validateInputSubscribeView()
        }
        subscribeUseAnotherServerCheckbox.setOnCheckedChangeListener { _, _ ->
            validateInputSubscribeView()
        }

        // Username/password validation on type
        val loginTextWatcher = AfterChangedTextWatcher {
            validateInputLoginView()
        }
        loginUsernameText.addTextChangedListener(loginTextWatcher)
        loginPasswordText.addTextChangedListener(loginTextWatcher)
        loginTokenText.addTextChangedListener(loginTextWatcher)
        loginAuthType.setOnCheckedChangeListener { _, _ ->
            loginPasswordText.text?.clear()
            loginTokenText.text?.clear()
            updateLoginAuthFields()
            validateInputLoginView()
        }

        // Build dialog
        val dialog = Dialog(requireContext(), R.style.Theme_App_FullScreenDialog)
        dialog.setContentView(view)

        // Initial validation
        validateInputSubscribeView()

        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // Show keyboard after the dialog is fully visible
        subscribeTopicText.postDelayed({
            val context = context ?: return@postDelayed // Dialog may be dismissed by now, e.g. when resuming after a permission prompt
            subscribeTopicText.requestFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(subscribeTopicText, InputMethodManager.SHOW_IMPLICIT)
        }, 200)
    }

    private fun onActionButtonClick() {
        val topic = subscribeTopicText.text.toString()
        val baseUrl = getBaseUrl()
        if (subscribeView.isVisible) {
            if (baseUrl != appBaseUrl && needsLocalNetworkPermission(requireContext())) {
                localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) // Self-hosted servers may be on the local network
            } else {
                checkReadAndMaybeShowLogin(baseUrl, topic)
            }
        } else if (loginView.isVisible) {
            loginAndMaybeDismiss(baseUrl, topic)
        }
    }

    private fun checkReadAndMaybeShowLogin(baseUrl: String, topic: String) {
        subscribeProgress.visibility = View.VISIBLE
        subscribeErrorText.visibility = View.GONE
        subscribeErrorTextImage.visibility = View.GONE
        enableSubscribeView(false)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val user = repository.getUser(baseUrl) // May be null
                val authorized = api.checkAuth(baseUrl, topic, user)
                if (authorized) {
                    Log.d(TAG, "Access granted to topic ${topicUrl(baseUrl, topic)}")
                    dismissDialog()
                } else {
                    if (user != null) {
                        Log.w(TAG, "Access not allowed to topic ${topicUrl(baseUrl, topic)}, but user already exists")
                        showErrorAndReenableSubscribeView(getString(R.string.auth_read_not_authorized))
                    } else {
                        Log.w(TAG, "Access not allowed to topic ${topicUrl(baseUrl, topic)}, showing login dialog")
                        val activity = activity ?: return@launch // We may have pressed "Cancel"
                        activity.runOnUiThread {
                            showLoginView(activity)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось проверить доступ к теме")
                
                // If this is an SSL certificate error, show the trust cert dialog
                // Never show the dialog for the app base URL
                if (isSSLException(e) && baseUrl != appBaseUrl) {
                    Log.d(TAG, "SSL certificate error detected, attempting to fetch certificate for user review")
                    handleSSLException(baseUrl)
                } else {
                    showErrorAndReenableSubscribeView(getString(R.string.auth_connection_failed))
                }
            }
        }
    }
    
    private fun isSSLException(e: Exception): Boolean {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is SSLHandshakeException || cause is SSLPeerUnverifiedException || cause is CertificateException) {
                return true
            }
            cause = cause.cause
        }
        return false
    }
    
    private fun handleSSLException(baseUrl: String) {
        // Try to fetch the server's certificate
        val activity = activity ?: return
        val certUtil = CertUtil.getInstance(requireContext())
        val certificate = certUtil.fetchServerCertificate(baseUrl)
        activity.runOnUiThread {
            if (certificate != null) {
                showCertificateTrustDialog(baseUrl, certificate)
            } else {
                // Could not fetch certificate, show generic SSL error
                showErrorAndReenableSubscribeView(getString(R.string.add_dialog_error_ssl_untrusted))
            }
        }
    }
    
    private fun showCertificateTrustDialog(baseUrl: String, certificate: X509Certificate) {
        subscribeProgress.visibility = View.GONE
        enableSubscribeView(true)
        
        TrustedCertificateFragment
            .newInstanceUnknown(certificate, baseUrl)
            .show(childFragmentManager, TrustedCertificateFragment.TAG)
    }
    
    // TrustedCertificateFragment.TrustedCertificateListener implementation
    override fun onCertificateTrusted(certificate: X509Certificate) {
        val baseUrl = getBaseUrl()
        val topic = subscribeTopicText.text.toString()
        Log.d(TAG, "Certificate trusted for $baseUrl, retrying connection")
        checkReadAndMaybeShowLogin(baseUrl, topic)
    }
    
    override fun onCertificateRejected() {
        Log.d(TAG, "Certificate rejected by user")
        showErrorAndReenableSubscribeView(getString(R.string.add_dialog_error_ssl_untrusted))
    }
    
    override fun onCertificateDeleted() {
        // Not used in AddFragment - this is only for the settings screen
    }

    private fun showErrorAndReenableSubscribeView(message: String?) {
        val activity = activity ?: return // We may have pressed "Cancel"
        activity.runOnUiThread {
            subscribeProgress.visibility = View.GONE
            subscribeErrorText.visibility = View.VISIBLE
            subscribeErrorText.text = message
            subscribeErrorTextImage.visibility = View.VISIBLE
            enableSubscribeView(true)
        }
    }

    private fun loginAndMaybeDismiss(baseUrl: String, topic: String) {
        loginProgress.visibility = View.VISIBLE
        loginErrorText.visibility = View.GONE
        loginErrorTextImage.visibility = View.GONE
        enableLoginView(false)
        val user = try {
            createLoginUser(baseUrl)
        } catch (_: IllegalArgumentException) {
            showErrorAndReenableLoginView(getString(R.string.auth_invalid_credentials))
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            Log.d(TAG, "Проверка права чтения темы")
            try {
                val authorized = api.checkAuth(baseUrl, topic, user)
                if (authorized) {
                    Log.d(TAG, "Право чтения подтверждено, сохранение учётных данных")
                    repository.addUser(user)
                    dismissDialog()
                } else {
                    Log.w(TAG, "Нет права чтения темы")
                    showErrorAndReenableLoginView(getString(R.string.auth_read_not_authorized))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось проверить доступ к теме")
                showErrorAndReenableLoginView(getString(R.string.auth_connection_failed))
            }
        }
    }

    private fun showErrorAndReenableLoginView(message: String?) {
        val activity = activity ?: return // We may have pressed "Cancel"
        activity.runOnUiThread {
            loginProgress.visibility = View.GONE
            loginErrorText.visibility = View.VISIBLE
            loginErrorText.text = message
            loginErrorTextImage.visibility = View.VISIBLE
            enableLoginView(true)
        }
    }

    private fun validateInputSubscribeView() {
        if (!this::actionMenuItem.isInitialized) return // As per crash seen in Google Play

        val baseUrl = getBaseUrl()
        val topic = subscribeTopicText.text.toString()
        val anotherServer = subscribeUseAnotherServerCheckbox.isChecked
        subscribeUseAnotherServerDescription.isVisible = anotherServer
        subscribeBaseUrlLayout.isVisible = anotherServer
        subscribeValidationJob?.cancel()
        actionMenuItem.isEnabled = false
        if (!validBaseUrl(baseUrl)) {
            subscribeInstantDeliveryBox.isVisible = false
            subscribeInstantDeliveryDescription.isVisible = false
            subscribeForegroundDescription.isVisible = BuildConfig.FIREBASE_AVAILABLE
            return
        }
        subscribeValidationJob = lifecycleScope.launch {
            val (canonical, endpoints, subscription) = withContext(Dispatchers.IO) {
                val canonical = repository.getCanonicalBaseUrl(baseUrl)
                val endpoints = if (repository.getServerProfiles().any { it.canonicalBaseUrl == canonical }) {
                    repository.getServerEndpoints(canonical)
                } else listOf(canonical)
                Triple(canonical, endpoints, repository.getSubscription(canonical, topic))
            }
            if (!subscribeView.isVisible) return@launch
            val instantToggleAllowed = BuildConfig.FIREBASE_AVAILABLE &&
                canonical == appBaseUrl && endpoints == listOf(appBaseUrl)
            subscribeInstantDeliveryBox.isVisible = instantToggleAllowed
            subscribeInstantDeliveryDescription.isVisible = instantToggleAllowed && subscribeInstantDeliveryCheckbox.isChecked
            subscribeForegroundDescription.isVisible = BuildConfig.FIREBASE_AVAILABLE && !instantToggleAllowed
            actionMenuItem.isEnabled = subscription == null && topic !in DISALLOWED_TOPICS &&
                validTopic(topic) && (!anotherServer || validUrl(baseUrl))
        }
    }

    private fun isTokenLogin() = loginAuthType.checkedRadioButtonId == R.id.add_dialog_login_auth_token

    private fun updateLoginAuthFields() {
        loginUsernameLayout.isVisible = !isTokenLogin()
        loginPasswordLayout.isVisible = !isTokenLogin()
        loginTokenLayout.isVisible = isTokenLogin()
    }

    private fun createLoginUser(baseUrl: String): User {
        return if (isTokenLogin()) {
            User(baseUrl, "", "", "token", loginTokenText.text.toString())
        } else {
            User(baseUrl, loginUsernameText.text.toString(), loginPasswordText.text.toString(), "basic", null)
        }.also { it.validate() }
    }

    private fun validateInputLoginView() {
        if (!this::actionMenuItem.isInitialized || !this::loginTokenText.isInitialized) return
        val valid = try {
            createLoginUser(getBaseUrl())
            true
        } catch (_: IllegalArgumentException) { false }
        loginTokenLayout.error = if (isTokenLogin() && loginTokenText.text?.isNotEmpty() == true && !valid) {
            getString(R.string.auth_invalid_credentials)
        } else null
        if (loginView.isVisible) actionMenuItem.isEnabled = valid
    }

    private fun dismissDialog() {
        lifecycleScope.launch(Dispatchers.Main) {
            if (!isAdded) return@launch
            val baseUrl = getBaseUrl()
            val topic = subscribeTopicText.text.toString()
            val instantChecked = subscribeInstantDeliveryCheckbox.isChecked
            val (canonical, endpoints) = withContext(Dispatchers.IO) {
                val canonical = repository.getCanonicalBaseUrl(baseUrl)
                canonical to repository.getServerEndpoints(canonical)
            }
            if (!isAdded) return@launch
            val instant = !BuildConfig.FIREBASE_AVAILABLE || canonical != appBaseUrl ||
                endpoints != listOf(appBaseUrl) || instantChecked
            lifecycle.withResumed {
                if (!isAdded) return@withResumed
                subscribeListener.onSubscribe(topic, canonical, instant)
                dismissAllowingStateLoss()
            }
        }
    }

    private fun getBaseUrl(): String {
        return if (subscribeUseAnotherServerCheckbox.isChecked) {
            subscriptionServerChoice.baseUrl(subscribeBaseUrlText.text.toString())
        } else {
            return defaultBaseUrl ?: appBaseUrl
        }
    }

    private fun showSubscribeView() {
        loginPasswordText.text?.clear()
        loginTokenText.text?.clear()
        resetSubscribeView()
        toolbar.setTitle(R.string.add_dialog_title)
        actionMenuItem.setTitle(R.string.add_dialog_button_subscribe)
        toolbar.setNavigationOnClickListener {
            dismiss()
        }
        loginView.visibility = View.GONE
        subscribeView.visibility = View.VISIBLE
        if (subscribeTopicText.requestFocus()) {
            val imm = activity?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(subscribeTopicText, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun showLoginView(activity: Activity) {
        resetLoginView()
        loginProgress.visibility = View.INVISIBLE
        toolbar.setTitle(R.string.add_dialog_login_title)
        actionMenuItem.setTitle(R.string.add_dialog_button_login)
        toolbar.setNavigationOnClickListener {
            showSubscribeView()
        }
        subscribeView.visibility = View.GONE
        loginView.visibility = View.VISIBLE
        validateInputLoginView()
        val focusView = if (isTokenLogin()) loginTokenText else loginUsernameText
        if (focusView.requestFocus()) {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(focusView, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun enableSubscribeView(enable: Boolean) {
        subscribeTopicText.isEnabled = enable
        subscribeBaseUrlText.isEnabled = enable
        subscribeInstantDeliveryCheckbox.isEnabled = enable
        subscribeUseAnotherServerCheckbox.isEnabled = enable
        actionMenuItem.isEnabled = enable
    }

    private fun resetSubscribeView() {
        subscribeProgress.visibility = View.GONE
        subscribeErrorText.visibility = View.GONE
        subscribeErrorTextImage.visibility = View.GONE
        enableSubscribeView(true)
    }

    private fun enableLoginView(enable: Boolean) {
        loginUsernameText.isEnabled = enable
        loginPasswordText.isEnabled = enable
        loginTokenText.isEnabled = enable
        for (index in 0 until loginAuthType.childCount) loginAuthType.getChildAt(index).isEnabled = enable
        actionMenuItem.isEnabled = false
        if (enable) validateInputLoginView()
    }

    private fun resetLoginView() {
        loginProgress.visibility = View.GONE
        loginErrorText.visibility = View.GONE
        loginErrorTextImage.visibility = View.GONE
        loginUsernameText.visibility = View.VISIBLE
        loginUsernameText.text?.clear()
        loginPasswordText.visibility = View.VISIBLE
        loginPasswordText.text?.clear()
        loginTokenText.text?.clear()
        loginAuthType.check(R.id.add_dialog_login_auth_basic)
        updateLoginAuthFields()
        enableLoginView(true)
    }

    companion object {
        const val TAG = "NtfyAddFragment"
        private val DISALLOWED_TOPICS = listOf("docs", "static", "file") // If updated, also update in server
    }
}
