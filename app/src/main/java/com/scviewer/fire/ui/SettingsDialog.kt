package com.scviewer.fire.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.scviewer.fire.R
import com.scviewer.fire.data.DomainRepository
import com.scviewer.fire.data.SettingsStore

/**
 * "Impostazioni" dialog — scelta interfaccia primaria (SCtv / sito) + controlli.
 *
 * Built with native views (SeekBar + buttons) so the Fire TV remote
 * navigates it out of the box. In cima c'è la riga segmented per la modalità
 * interfaccia: le sezioni legate al sito (puntatore, UA) sono visibili SOLO
 * in modalità "site", la qualità resta sempre accessibile. [onSaved] riceve
 * `modeChanged` così il chiamante (MainActivity o SctvActivity) può fare il
 * routing quando l'utente ha cambiato interfaccia.
 */
class SettingsDialog(
    context: Context,
    private val onSaved: (Boolean) -> Unit,
    private val onActiveChange: ((Dialog?) -> Unit)? = null
) : Dialog(context, R.style.SCOverlay) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.dialog_settings)
        window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            setDimAmount(0.6f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        // -- Interfaccia primaria (segmented in cima) -------------------------
        val initialMode = SettingsStore.getUiMode(context)
        var uiMode = initialMode
        val sctvBtn = findViewById<Button>(R.id.settingsModeSctv)
        val siteBtn = findViewById<Button>(R.id.settingsModeSite)
        val pointerSection = findViewById<View>(R.id.settingsPointerSection)
        val uaSection = findViewById<View>(R.id.settingsUaSection)

        fun renderModeRow() {
            val sctvSelected = uiMode == SettingsStore.UI_MODE_SCTV
            sctvBtn.setBackgroundResource(
                if (sctvSelected) R.drawable.bg_sctv_button_primary
                else R.drawable.bg_sctv_button_ghost
            )
            sctvBtn.setTextColor(
                context.getColor(
                    if (sctvSelected) R.color.sctv_text_primary
                    else R.color.sctv_text_secondary
                )
            )
            siteBtn.setBackgroundResource(
                if (sctvSelected) R.drawable.bg_sctv_button_ghost
                else R.drawable.bg_sctv_button_primary
            )
            siteBtn.setTextColor(
                context.getColor(
                    if (sctvSelected) R.color.sctv_text_secondary
                    else R.color.sctv_text_primary
                )
            )
            // Puntatore e UA esistono solo nel sito: fuori modalità site sono
            // GONE (non solo invisibili) così non restano nel ciclo di focus.
            val siteVisible = uiMode == SettingsStore.UI_MODE_SITE
            pointerSection.visibility = if (siteVisible) View.VISIBLE else View.GONE
            uaSection.visibility = if (siteVisible) View.VISIBLE else View.GONE
        }
        renderModeRow()

        sctvBtn.setOnClickListener {
            uiMode = SettingsStore.UI_MODE_SCTV
            renderModeRow()
        }
        siteBtn.setOnClickListener {
            uiMode = SettingsStore.UI_MODE_SITE
            renderModeRow()
        }

        // -- Velocità puntatore (solo modalità sito) --------------------------
        val valueText = findViewById<TextView>(R.id.settingsSpeedValue)
        val seek = findViewById<SeekBar>(R.id.settingsSpeedSeek)

        val current = SettingsStore.getCursorSpeed(context)
        seek.max = SettingsStore.MAX_SPEED - SettingsStore.MIN_SPEED
        seek.progress = current - SettingsStore.MIN_SPEED
        valueText.text = context.getString(R.string.settings_speed_value, current)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                valueText.text = context.getString(
                    R.string.settings_speed_value,
                    progress + SettingsStore.MIN_SPEED
                )
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}

            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        // Qualità massima (3 stop: Auto/720p/480p), applicata subito.
        val qualityText = findViewById<TextView>(R.id.settingsQualityValue)
        val qualitySeek = findViewById<SeekBar>(R.id.settingsQualitySeek)
        val qualityLabels = listOf(
            context.getString(R.string.settings_quality_auto),
            context.getString(R.string.settings_quality_720),
            context.getString(R.string.settings_quality_480)
        )
        qualitySeek.progress = SettingsStore.getQualityStop(context)
        qualityText.text = qualityLabels[qualitySeek.progress.coerceIn(0, 2)]
        qualitySeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                qualityText.text = qualityLabels[progress.coerceIn(0, 2)]
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        // Video 1080p/4K Movy + audio ITA (allineato sull'intro): toggle ON/OFF.
        val movyToggle = findViewById<Button>(R.id.settingsMovyToggle)
        var movyValue = SettingsStore.getMovyFhdEnabled(context)
        fun renderMovy() {
            movyToggle.text = context.getString(
                if (movyValue) R.string.settings_ua_on else R.string.settings_ua_off
            )
        }
        renderMovy()
        movyToggle.setOnClickListener {
            movyValue = !movyValue
            renderMovy()
        }

        // Navigazione del sito: D-pad spaziale (default) o puntatore.
        val navToggle = findViewById<Button>(R.id.settingsNavToggle)
        var navPointer = SettingsStore.getSitePointerMode(context)
        navToggle.text = context.getString(
            if (navPointer) R.string.settings_nav_pointer else R.string.settings_nav_dpad
        )
        navToggle.setOnClickListener {
            navPointer = !navPointer
            navToggle.text = context.getString(
                if (navPointer) R.string.settings_nav_pointer else R.string.settings_nav_dpad
            )
        }

        // UA alternativo (anti-blocco): toggle ON/OFF, salvato con Salva.
        val uaToggle = findViewById<Button>(R.id.settingsUaToggle)
        var uaValue = SettingsStore.getAlternateUa(context)
        uaToggle.text = context.getString(
            if (uaValue) R.string.settings_ua_on else R.string.settings_ua_off
        )
        uaToggle.setOnClickListener {
            uaValue = !uaValue
            uaToggle.text = context.getString(
                if (uaValue) R.string.settings_ua_on else R.string.settings_ua_off
            )
        }

        // -- Cast Chromecast (C1) --------------------------------------------
        // App ID del receiver custom (vuoto = Default Media Receiver). Il
        // cambio ha effetto alla riapertura dell'app: il framework GMS legge
        // l'OptionsProvider quando CastContext viene creato.
        val castAppIdEdit = findViewById<EditText>(R.id.settingsCastAppId)
        castAppIdEdit.setText(SettingsStore.getCastAppId(context))

        // Cast finto (DEBUG ONLY): RemoteMediaClient stub per provare il
        // telecomando senza Chromecast. Nei build release la voce esiste nel
        // layout ma resta nascosta (e il flag non viene mai letto).
        val fakeToggle = findViewById<Button>(R.id.settingsCastFakeToggle)
        var fakeValue = SettingsStore.getCastFake(context)
        fun renderFake() {
            fakeToggle.text = context.getString(
                if (fakeValue) R.string.settings_cast_fake_on else R.string.settings_cast_fake_off
            )
        }
        renderFake()
        fakeToggle.setOnClickListener {
            fakeValue = !fakeValue
            renderFake()
        }
        if (!com.scviewer.fire.BuildConfig.DEBUG) fakeToggle.visibility = View.GONE

        // -- Dominio catalogo (stato + override manuale) -----------------------
        val domainRepo = DomainRepository.get(context)
        val card = findViewById<LinearLayout>(R.id.settingsContent)
        val buttonsRow = findViewById<View>(R.id.settingsCancel)?.parent as? View
        val insertAt = if (card != null && buttonsRow != null) card.indexOfChild(buttonsRow) else -1
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val statusText = TextView(context).apply {
            setTextColor(0xFFA1A1AA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        fun renderDomainStatus() {
            val st = domainRepo.getStatus()
            val sourceLabel = when (st.source) {
                DomainRepository.DomainStatus.Source.UPSTREAM ->
                    context.getString(R.string.settings_domain_source_upstream)
                DomainRepository.DomainStatus.Source.USER ->
                    context.getString(R.string.settings_domain_source_user)
                DomainRepository.DomainStatus.Source.PROMOTED ->
                    context.getString(R.string.settings_domain_source_promoted)
                else -> context.getString(R.string.settings_domain_source_none)
            }
            statusText.text = buildString {
                append(context.getString(R.string.settings_domain_status, sourceLabel))
                if (st.activeUrl.isNotBlank()) append("\n").append(st.activeUrl)
                if (st.lastMessage.isNotBlank()) append("\n").append(st.lastMessage)
                if (st.needsUserInput) append("\n").append(context.getString(R.string.domain_needs_input))
            }
        }

        val domainTitle = TextView(context).apply {
            text = context.getString(R.string.settings_domain_label)
            setTextColor(0xFFA1A1AA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        val domainHint = TextView(context).apply {
            text = context.getString(R.string.settings_domain_hint)
            setTextColor(0xFF71717A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        val domainEdit = EditText(context).apply {
            id = View.generateViewId()
            val st = domainRepo.getStatus()
            setText(st.userUrl ?: st.activeUrl)
            hint = "https://streamingcommunityz.eat/"
            setTextColor(0xFFF4F4F5.toInt())
            setHintTextColor(0xFF71717A.toInt())
            setBackgroundResource(R.drawable.bg_sctv_card)
            setPadding(dp(12), 0, dp(12), 0)
            gravity = Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val applyDomainBtn = Button(context).apply {
            text = context.getString(R.string.settings_domain_apply)
            setBackgroundResource(R.drawable.bg_sctv_button_primary)
            isAllCaps = false
            setTextColor(context.getColor(R.color.sctv_text_primary))
            setOnClickListener {
                val raw = domainEdit.text?.toString().orEmpty().trim()
                if (domainRepo.setUserDomain(raw)) {
                    Toast.makeText(context, R.string.domain_user_saved, Toast.LENGTH_SHORT).show()
                    domainEdit.setText(domainRepo.currentDomain())
                    renderDomainStatus()
                } else {
                    Toast.makeText(context, R.string.domain_user_invalid, Toast.LENGTH_SHORT).show()
                }
            }
        }
        val clearDomainBtn = Button(context).apply {
            text = context.getString(R.string.settings_domain_clear)
            setBackgroundResource(R.drawable.bg_sctv_button_ghost)
            isAllCaps = false
            setTextColor(context.getColor(R.color.sctv_text_secondary))
            setOnClickListener {
                domainRepo.clearUserDomain()
                domainEdit.setText(domainRepo.currentDomain())
                renderDomainStatus()
            }
        }
        renderDomainStatus()

        if (card != null && insertAt >= 0) {
            val section = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(domainTitle)
                addView(domainHint, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) })
                addView(statusText, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) })
                addView(domainEdit, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(44)
                ).apply { topMargin = dp(8) })
                addView(applyDomainBtn, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(44)
                ).apply { topMargin = dp(10) })
                addView(clearDomainBtn, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(42)
                ).apply { topMargin = dp(8) })
            }
            card.addView(section, insertAt, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) })
        }

        if (card != null && insertAt >= 0) {
            val feedbackBtn = Button(context).apply {
                text = context.getString(R.string.settings_feedback_label)
                setBackgroundResource(R.drawable.bg_sctv_button_ghost)
                isAllCaps = false
                setTextColor(context.getColor(R.color.sctv_text_secondary))
                setOnClickListener { FeedbackDialog.show(context) }
            }
            card.addView(feedbackBtn, insertAt, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42)
            ).apply { topMargin = dp(8) })
        }

        findViewById<Button>(R.id.settingsCancel).setOnClickListener { dismiss() }
        findViewById<Button>(R.id.settingsSave).setOnClickListener {
            val modeChanged = uiMode != initialMode
            val v = seek.progress + SettingsStore.MIN_SPEED
            SettingsStore.setUiMode(context, uiMode)
            SettingsStore.setCursorSpeed(context, v)
            SettingsStore.setQualityStop(context, qualitySeek.progress)
            SettingsStore.setMovyFhdEnabled(context, movyValue)
            SettingsStore.setAlternateUa(context, uaValue)
            SettingsStore.setSitePointerMode(context, navPointer)
            SettingsStore.setCastAppId(context, castAppIdEdit.text.toString())
            if (com.scviewer.fire.BuildConfig.DEBUG) SettingsStore.setCastFake(context, fakeValue)
            // Apply domain field on Save as well; un dominio non valido
            // annulla il salvataggio così l'utente lo corregge.
            val rawDomain = domainEdit.text?.toString().orEmpty().trim()
            val currentDomain = domainRepo.getStatus().let { it.userUrl ?: it.activeUrl }
            if (rawDomain.isNotBlank() && rawDomain != currentDomain) {
                if (!domainRepo.setUserDomain(rawDomain)) {
                    Toast.makeText(context, R.string.domain_user_invalid, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
            }
            onSaved.invoke(modeChanged)
            Toast.makeText(
                context,
                context.getString(R.string.settings_saved_toast, v),
                Toast.LENGTH_SHORT
            ).show()
            dismiss()
        }
    }

    override fun show() {
        super.show()
        onActiveChange?.invoke(this)
        setOnDismissListener { onActiveChange?.invoke(null) }
        // Land the remote focus on the first visible control: in modalità
        // SCtv la seek della velocità è GONE, quindi si parte dai bottoni
        // segmented; in modalità sito dalla seek velocità come prima.
        val first = findViewById<Button>(R.id.settingsModeSctv)
        val speedSeek = findViewById<SeekBar>(R.id.settingsSpeedSeek)
        if (SettingsStore.isSctvMode(context)) first.requestFocus()
        else speedSeek.requestFocus()
    }
}
