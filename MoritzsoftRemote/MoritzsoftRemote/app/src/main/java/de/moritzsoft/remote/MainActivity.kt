package de.moritzsoft.remote

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import de.moritzsoft.remote.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var prefs: Prefs
    private val client = RemoteClient()
    private val main = Handler(Looper.getMainLooper())

    private var imeVisible = false
    private var connectFromSetup = false

    // Tastatur-Eingabe-Diff
    private var prevText = ""
    private var suppress = false

    // Pfeil-Auto-Repeat
    private val arrowHandlers = HashMap<View, Runnable>()
    private val holdDelay = 340L
    private val repeatEvery = 165L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        prefs = Prefs(this)

        // helle Icons in Status-/Navbar (dunkler Hintergrund)
        WindowInsetsControllerCompat(window, b.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        setupInsets()
        setupTrackpad()
        setupDpad()
        setupKeyboard()
        setupSettingsOverlay()

        client.onState = ::onState

        prefs.sensitivity.let { b.trackpad.sensitivity = it }

        if (prefs.isConfigured) {
            // direkt verbinden
            client.connect(prefs.host, prefs.port, prefs.key)
        } else {
            showSetup(firstRun = true)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSetupVisible() && prefs.isConfigured) {
                    hideSetup()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onDestroy() {
        client.close()
        super.onDestroy()
    }

    // ---------------- Insets / IME ----------------
    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())

            v.updatePadding(
                left = sys.left,
                top = sys.top,
                right = sys.right,
                bottom = if (imeVisible) ime.bottom else sys.bottom
            )

            // Tastatur offen -> D-Pad ausblenden, Trackpad füllt den Platz darüber
            b.dpadContainer.visibility = if (imeVisible) View.GONE else View.VISIBLE
            b.handleLine.isSelected = imeVisible
            WindowInsetsCompat.CONSUMED
        }
    }

    // ---------------- Trackpad ----------------
    private fun setupTrackpad() {
        b.trackpad.onMove = { dx, dy -> client.move(dx, dy) }
        b.trackpad.onScroll = { dx, dy -> client.scroll(dx, dy) }
        b.trackpad.onClick = { btn, action -> client.click(btn, action) }
        b.trackpad.onFirstTouch = { b.hint.visibility = View.GONE }
    }

    // ---------------- D-Pad ----------------
    private fun setupDpad() {
        bindArrow(b.btnUp, "up")
        bindArrow(b.btnDown, "down")
        bindArrow(b.btnLeft, "left")
        bindArrow(b.btnRight, "right")
        b.btnEnter.setOnClickListener { client.key("enter") }
    }

    @Suppress("ClickableViewAccessibility")
    private fun bindArrow(v: View, dir: String) {
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    client.arrow(dir, "press")          // sofort einmal
                    val r = object : Runnable {
                        override fun run() {
                            client.arrow(dir, "press")
                            main.postDelayed(this, repeatEvery)
                        }
                    }
                    arrowHandlers[view] = r
                    main.postDelayed(r, holdDelay)       // dann erst wiederholen
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    arrowHandlers.remove(view)?.let { main.removeCallbacks(it) }
                    true
                }
                else -> false
            }
        }
    }

    // ---------------- Tastatur ----------------
    private fun setupKeyboard() {
        b.handle.setOnClickListener { toggleKeyboard() }

        b.kbCatcher.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b2: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppress) return
                val cur = s?.toString() ?: ""
                // gemeinsamer Präfix
                var p = 0
                val mn = minOf(cur.length, prevText.length)
                while (p < mn && cur[p] == prevText[p]) p++
                val removed = prevText.length - p
                val added = if (p <= cur.length) cur.substring(p) else ""
                if (removed > 0) repeat(removed) { client.key("backspace") }
                if (added.isNotEmpty()) client.type(added)
                prevText = cur

                // Feld nicht unbegrenzt wachsen lassen
                if (cur.length > 400) {
                    suppress = true
                    b.kbCatcher.setText("")
                    prevText = ""
                    suppress = false
                }
            }
        })

        b.kbCatcher.setOnEditorActionListener { _, actionId, event ->
            val enter = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (enter) { client.key("enter"); true } else false
        }

        b.kbCatcher.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DEL &&
                event.action == KeyEvent.ACTION_DOWN &&
                b.kbCatcher.text.isNullOrEmpty()
            ) {
                client.key("backspace"); true
            } else false
        }
    }

    private fun toggleKeyboard() {
        val controller = WindowCompat.getInsetsController(window, b.kbCatcher)
        if (imeVisible) {
            controller.hide(WindowInsetsCompat.Type.ime())
            b.kbCatcher.clearFocus()
        } else {
            suppress = true
            b.kbCatcher.setText("")
            prevText = ""
            suppress = false
            b.kbCatcher.requestFocus()
            controller.show(WindowInsetsCompat.Type.ime())
        }
    }

    // ---------------- Settings / Setup-Overlay ----------------
    private fun setupSettingsOverlay() {
        b.settings.setOnClickListener { showSetup(firstRun = false) }

        val s = b.setup
        s.inSens.addOnChangeListener { _, value, _ ->
            b.setup.sensLabel.text = getString(R.string.sensitivity) + "  ·  ${"%.1f".format(value)}x"
        }

        s.btnConnect.setOnClickListener {
            val host = s.inHost.text.toString().trim()
            val port = s.inPort.text.toString().trim().ifBlank { "8765" }
            val key = s.inKey.text.toString()
            val sens = s.inSens.value

            if (host.isEmpty()) {
                setStatus(getString(R.string.status_hostmissing), R.color.err)
                return@setOnClickListener
            }
            prefs.save(host, port, key, sens)
            b.trackpad.sensitivity = sens

            // Tastatur ausblenden falls offen
            WindowCompat.getInsetsController(window, b.root)
                .hide(WindowInsetsCompat.Type.ime())

            connectFromSetup = true
            setStatus(getString(R.string.status_connecting), R.color.sub_grey)
            client.connect(host, port, key)
        }

        // Tippen auf den abgedunkelten Bereich schließt NICHT (verhindert versehentliches Verlassen
        // beim First-Run); nur über Verbinden geht's weiter. Bei späteren Aufrufen darf man zurück.
        s.root.setOnClickListener { /* schluckt Klicks */ }
    }

    private fun showSetup(firstRun: Boolean) {
        val s = b.setup
        s.inHost.setText(prefs.host)
        s.inPort.setText(prefs.port)
        s.inKey.setText(prefs.key)
        val snapped = (Math.round(prefs.sensitivity.coerceIn(0.5f, 3.0f) * 10f) / 10f)
        s.inSens.value = snapped
        b.setup.sensLabel.text = getString(R.string.sensitivity) + "  ·  ${"%.1f".format(snapped)}x"
        setStatus("", R.color.sub_grey)
        s.root.visibility = View.VISIBLE
    }

    private fun hideSetup() {
        b.setup.root.visibility = View.GONE
    }

    private fun setStatus(text: String, colorRes: Int) {
        b.setup.setupStatus.text = text
        b.setup.setupStatus.setTextColor(getColor(colorRes))
    }

    // ---------------- Verbindungs-Status ----------------
    private fun onState(state: RemoteClient.State) {
        val colorRes = when (state) {
            RemoteClient.State.CONNECTED -> R.color.ok
            RemoteClient.State.CONNECTING -> R.color.purple
            else -> R.color.err
        }
        tintDot(getColor(colorRes))

        when (state) {
            RemoteClient.State.CONNECTED -> {
                if (b.setup.root.visibility == View.VISIBLE) hideSetup()
                connectFromSetup = false
            }
            RemoteClient.State.AUTH_FAILED -> {
                if (!isSetupVisible()) showSetup(false)
                setStatus(getString(R.string.status_authfail), R.color.err)
                connectFromSetup = false
            }
            RemoteClient.State.DISCONNECTED -> {
                if (connectFromSetup && isSetupVisible()) {
                    setStatus("Verbindung fehlgeschlagen", R.color.err)
                }
            }
            RemoteClient.State.CONNECTING -> { /* dot lila */ }
        }
    }

    private fun isSetupVisible() = b.setup.root.visibility == View.VISIBLE

    private fun tintDot(color: Int) {
        val d = DrawableCompat.wrap(b.dot.background.mutate())
        DrawableCompat.setTint(d, color)
        b.dot.background = d
    }
}
