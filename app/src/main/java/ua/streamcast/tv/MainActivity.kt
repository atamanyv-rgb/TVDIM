package ua.streamcast.tv

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val forceSetup = intent.getBooleanExtra("force_setup", false)
        val saved = prefs.getSession()
        if (!forceSetup && saved != null) {
            startActivity(Intent(this, PlayerActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_main)

        val inputPortalUrl = findViewById<EditText>(R.id.inputPortalUrl)
        val inputServerUrl = findViewById<EditText>(R.id.inputServerUrl)
        val inputUsernameOrToken = findViewById<EditText>(R.id.inputUsernameOrToken)
        val inputPassword = findViewById<EditText>(R.id.inputPassword)
        val checkSelfSigned = findViewById<CheckBox>(R.id.checkAllowSelfSigned)
        val textError = findViewById<TextView>(R.id.textError)
        val btnConnect = findViewById<Button>(R.id.btnConnect)
        val progress = findViewById<ProgressBar>(R.id.progressConnect)

        if (saved != null) {
            inputServerUrl.setText(saved.serverUrl)
            inputUsernameOrToken.setText(saved.token)
            checkSelfSigned.isChecked = saved.allowSelfSigned
        }

        btnConnect.setOnClickListener {
            textError.visibility = View.GONE
            val allowSelfSigned = checkSelfSigned.isChecked
            val portalRaw = inputPortalUrl.text.toString().trim()
            val serverRaw = inputServerUrl.text.toString().trim()
            val userOrToken = inputUsernameOrToken.text.toString().trim()
            val password = inputPassword.text.toString().trim()

            progress.visibility = View.VISIBLE
            btnConnect.isEnabled = false

            scope.launch {
                val result = if (portalRaw.isNotEmpty()) {
                    val parsed = ApiClient.parsePortalOrM3uLink(portalRaw)
                    if (parsed == null) {
                        Result.failure(Exception("Невірне посилання. Очікується .../?watch=ТОКЕН або .../playlist/ТОКЕН.m3u"))
                    } else {
                        ApiClient.fetchPortalByToken(parsed.first, parsed.second, allowSelfSigned)
                    }
                } else {
                    if (serverRaw.isEmpty() || userOrToken.isEmpty()) {
                        Result.failure(Exception("Вкажіть посилання порталу або адресу сервера та логін/токен"))
                    } else {
                        val normalizedServer = if (serverRaw.startsWith("http://") || serverRaw.startsWith("https://")) {
                            serverRaw
                        } else {
                            "https://$serverRaw"
                        }
                        if (password.isNotEmpty()) {
                            ApiClient.fetchViaXtream(normalizedServer, userOrToken, password, allowSelfSigned)
                        } else {
                            ApiClient.fetchPortalByToken(normalizedServer, userOrToken, allowSelfSigned)
                        }
                    }
                }

                progress.visibility = View.GONE
                btnConnect.isEnabled = true

                result.onSuccess { payload ->
                    prefs.saveSession(payload.resolvedBaseUrl, payload.resolvedToken, allowSelfSigned)
                    startActivity(Intent(this@MainActivity, PlayerActivity::class.java))
                    finish()
                }.onFailure { err ->
                    textError.text = err.message ?: "Не вдалося підключитися до сервера"
                    textError.visibility = View.VISIBLE
                }
            }
        }
    }
}
