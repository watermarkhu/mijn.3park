package com.watermarkhu.mijn3park

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

class ParkFragment : Fragment(R.layout.fragment_park) {

    private val vm: AppViewModel by activityViewModels()
    private val prefs get() = vm.prefs
    private val api get() = TwoParkApi.instance

    private lateinit var currentProduct: TextView
    private lateinit var plateInput: MaterialAutoCompleteTextView
    private lateinit var plateChips: ChipGroup
    private lateinit var platePicker: PlatePicker
    private lateinit var statusText: TextView
    private lateinit var toggleButton: MaterialButton
    private lateinit var progress: LinearProgressIndicator
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var balanceText: TextView
    private lateinit var topupChip: View
    private lateinit var statusCard: MaterialCardView
    private lateinit var endTimeRow: View
    private lateinit var endTimeLabel: TextView
    private lateinit var endTimeClear: MaterialButton
    private lateinit var plateChipsScroll: View
    private lateinit var activeSessionsTitle: TextView
    private lateinit var activeSessionsContainer: LinearLayout

    /** Planned end picked for the next start; 0 means open-ended. */
    private var selectedEndAt: Long = 0L
    private var countdownJob: Job? = null
    private var activeRows: List<Pair<View, ActiveParkingSession>> = emptyList()
    private var isBusy = false

    private var appState = AppState()
    private var refreshOnResume = false

    /** Permit products (fixed plate) have no balance, no start/stop. */
    private val isPermitProduct: Boolean
        get() = (appState.details?.fixedPlate != null) || (appState.selectedProduct?.hasFixedPlate == true)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        currentProduct = view.findViewById(R.id.currentProduct)
        plateInput = view.findViewById(R.id.plateInput)
        plateChips = view.findViewById(R.id.plateChips)
        platePicker = PlatePicker(
            requireContext(),
            plateInput,
            plateChips,
            view.findViewById<TextView>(R.id.plateCountryStrip),
            view.findViewById<TextView>(R.id.plateCountryStripEnd),
        ).apply {
            onEditFavorite = { showFavoriteDialog(it) }
            onAddFavorite = { prefill -> showFavoriteDialog(null, prefillPlate = prefill) }
            onRemoveLocal = { plate ->
                prefs.savedPlates = prefs.savedPlates.filter { it != plate }
                renderPlateChips()
            }
        }
        statusText = view.findViewById(R.id.statusText)
        toggleButton = view.findViewById(R.id.toggleButton)
        progress = view.findViewById(R.id.progress)
        swipeRefresh = view.findViewById(R.id.swipeRefresh)
        balanceText = view.findViewById(R.id.balanceText)
        topupChip = view.findViewById(R.id.topupChip)
        statusCard = view.findViewById(R.id.statusCard)
        endTimeRow = view.findViewById(R.id.endTimeRow)
        endTimeLabel = view.findViewById(R.id.endTimeLabel)
        endTimeClear = view.findViewById(R.id.endTimeClear)
        plateChipsScroll = view.findViewById(R.id.plateChipsScroll)
        activeSessionsTitle = view.findViewById(R.id.activeSessionsTitle)
        activeSessionsContainer = view.findViewById(R.id.activeSessionsContainer)

        selectedEndAt = savedInstanceState?.getLong(KEY_SELECTED_END_AT, 0L) ?: 0L

        topupChip.setOnClickListener { showTopupDialog() }
        endTimeLabel.setOnClickListener { showEndTimePicker() }
        endTimeClear.setOnClickListener {
            selectedEndAt = 0L
            renderState()
        }
        toggleButton.setOnClickListener { onStartParking() }

        swipeRefresh.setOnRefreshListener { refresh() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.state.collect { state ->
                    appState = state
                    renderProduct()
                    renderPlateAdapter()
                    renderPlateChips()
                    renderBalance()
                    renderState()
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.refreshDone.collect { swipeRefresh.isRefreshing = false }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ParkingService.onStateChanged = {
            setBusy(false)
            renderState()
            ParkingService.lastError?.let { error ->
                Toast.makeText(requireContext(), error, Toast.LENGTH_LONG).show()
                ParkingService.lastError = null
            }
        }
        renderState()
        if (refreshOnResume) {
            refreshOnResume = false
            refresh()
        }
    }

    override fun onPause() {
        countdownJob?.cancel()
        ParkingService.onStateChanged = null
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_SELECTED_END_AT, selectedEndAt)
    }

    private fun refresh() {
        swipeRefresh.isRefreshing = true
        vm.refresh()
    }

    // --- Actions ---

    private fun onStartParking() {
        if (vm.health.value != HealthState.OK) {
            Toast.makeText(requireContext(), R.string.health_unreliable_message, Toast.LENGTH_LONG).show()
            return
        }
        val plate = normalizePlate(plateInput.text?.toString().orEmpty())
        if (plate.isBlank()) {
            Toast.makeText(requireContext(), R.string.error_no_plate, Toast.LENGTH_SHORT).show()
            return
        }
        appState.details?.let { details ->
            if ((plate == details.fixedPlate) && details.fixedPlateActive) {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.fixed_plate_covered, plate),
                    Toast.LENGTH_LONG,
                ).show()
                return
            }
        }
        val productId = prefs.productId
        if (productId.isBlank()) {
            Toast.makeText(requireContext(), R.string.error_no_product, Toast.LENGTH_SHORT).show()
            return
        }
        if (prefs.activeSessions.any { it.productId == productId && it.plate == plate }) {
            Toast.makeText(
                requireContext(),
                getString(R.string.session_already_active, plate),
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        // Drop stale end times that passed while idle; never start in the past.
        if ((selectedEndAt > 0L) && (selectedEndAt <= System.currentTimeMillis())) {
            selectedEndAt = 0L
            renderState()
            Toast.makeText(requireContext(), R.string.error_past_time, Toast.LENGTH_LONG).show()
            return
        }

        val endAt = selectedEndAt
        selectedEndAt = 0L
        prefs.rememberPlate(plate)
        renderPlateChips()
        renderState()
        setBusy(busy = true)
        val location = appState.selectedProduct?.location ?: prefs.productLocation.takeIf { it.isNotBlank() }
        ParkingService.start(requireContext(), productId, location, plate, endAt)
    }

    private fun onStopSession(session: ActiveParkingSession) {
        if (vm.health.value != HealthState.OK) {
            Toast.makeText(requireContext(), R.string.health_unreliable_message, Toast.LENGTH_LONG).show()
            return
        }
        setBusy(busy = true)
        ParkingService.stop(requireContext(), session.productId, session.actionId, session.plate)
    }

    // --- Rendering ---

    private fun renderProduct() {
        currentProduct.text = appState.selectedProduct?.displayName ?: prefs.productName
    }

    private fun renderPlateAdapter() {
        val details = appState.details ?: return
        val suggestions =
            (listOfNotNull(details.fixedPlate) + appState.members.map { it.plate } + prefs.savedPlates).distinct()
        platePicker.setSuggestions(suggestions)
        // Prefill the fixed plate when the field is still empty.
        details.fixedPlate?.let { fixed ->
            if (plateInput.text.isNullOrBlank()) {
                platePicker.setText(fixed)
            }
        }
    }

    private fun renderBalance() {
        val details = appState.details
        if (details?.fixedPlate != null) {
            balanceText.isVisible = false
            topupChip.isVisible = false
            return
        }
        val balance = appState.balance.ifBlank { prefs.lastBalance }
        if (balance.isNotBlank()) {
            balanceText.text = getString(R.string.balance_label, balance)
            balanceText.isVisible = true
            topupChip.isVisible = true
        } else {
            balanceText.isVisible = false
            topupChip.isVisible = false
        }
    }

    private fun renderPlateChips() {
        platePicker.render(
            members = appState.members,
            fixedPlate = appState.details?.fixedPlate,
            savedPlates = prefs.savedPlates,
        )
    }

    private fun renderActiveSessions() {
        val sessions = prefs.activeSessions.sortedWith(
            compareBy({ it.productId != prefs.productId }, { it.since }, { it.plate }),
        )
        activeSessionsTitle.isVisible = sessions.isNotEmpty()
        activeSessionsContainer.isVisible = sessions.isNotEmpty()
        activeSessionsContainer.removeAllViews()
        val rows = mutableListOf<Pair<View, ActiveParkingSession>>()
        sessions.forEach { session ->
            val row = layoutInflater.inflate(R.layout.item_active_session, activeSessionsContainer, false)
            bindActiveSession(row, session)
            activeSessionsContainer.addView(row)
            rows.add(row to session)
        }
        activeRows = rows
    }

    private fun bindActiveSession(row: View, session: ActiveParkingSession) {
        val plate: TextView = row.findViewById(R.id.sessionPlate)
        val badge: TextView = row.findViewById(R.id.sessionBadge)
        val nickname: TextView = row.findViewById(R.id.sessionNickname)
        val product: TextView = row.findViewById(R.id.sessionProduct)
        val since: TextView = row.findViewById(R.id.sessionSince)
        val stop: MaterialButton = row.findViewById(R.id.sessionStopButton)

        plate.text = session.plate
        nickname.text = session.nickname.orEmpty()
        nickname.isVisible = !session.nickname.isNullOrBlank()
        badge.setText(R.string.session_planned_badge)
        badge.isVisible = session.fromPlan
        val productName = if (session.productId == prefs.productId) {
            prefs.productName
        } else {
            appState.products.firstOrNull { it.id == session.productId }?.displayName.orEmpty()
        }
        product.text = getString(R.string.session_product, productName)
        product.isVisible = session.productId != prefs.productId && productName.isNotBlank()
        since.text = getString(R.string.session_since, formatClock(session.since))
        updateSessionEnd(row, session)

        stop.contentDescription = getString(R.string.stop_session_for, session.plate)
        stop.isEnabled = !isBusy
        stop.setOnClickListener { onStopSession(session) }
    }

    private fun updateSessionEnd(row: View, session: ActiveParkingSession) {
        val endView: TextView = row.findViewById(R.id.sessionEnd)
        if (session.endAt <= 0L) {
            endView.setText(R.string.session_open_ended)
            return
        }
        val remaining = (session.endAt - System.currentTimeMillis()).coerceAtLeast(0L)
        endView.text = getString(
            R.string.session_ends_in_at,
            formatRemaining(remaining),
            formatEndShort(session.endAt),
        )
    }

    private fun formatClock(millis: Long): String =
        SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(if (millis > 0L) millis else System.currentTimeMillis()))

    // --- Balance top-up ---

    private fun showTopupDialog() {
        if (isPermitProduct) {
            Toast.makeText(requireContext(), R.string.topup_none, Toast.LENGTH_LONG).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val options = api.getTopupOptions(prefs.productId)
                if (options.isEmpty()) {
                    Toast.makeText(requireContext(), R.string.topup_none, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val labels = options.map { "€ " + it.replace('.', ',') }.toTypedArray()
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.topup_title)
                    .setItems(labels) { _, which -> startTopup(options[which]) }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            } catch (_: AuthFailedException) {
                vm.reportSessionExpired()
            } catch (_: SessionExpiredException) {
                vm.reportSessionExpired()
            } catch (e: Exception) {
                Toast.makeText(requireContext(), e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun startTopup(amount: String) {
        val categoryId = appState.products.firstOrNull { it.id == prefs.productId }?.categoryId
            ?.takeIf { it.isNotBlank() }
            ?: prefs.productCategoryId
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val forward = api.startTopup(categoryId, prefs.productId, amount)
                val browserUrl = api.resolveTopupBrowserUrl(forward)
                refreshOnResume = true
                startActivity(Intent(Intent.ACTION_VIEW, browserUrl.toUri()))
            } catch (_: AuthFailedException) {
                vm.reportSessionExpired()
            } catch (_: SessionExpiredException) {
                vm.reportSessionExpired()
            } catch (e: Exception) {
                Toast.makeText(requireContext(), e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    // --- Account favorites (named plates) ---

    private fun showFavoriteDialog(member: Member?, prefillPlate: String? = null) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_favorite, null)
        val plateField = dialogView.findViewById<TextInputEditText>(R.id.favPlate)
        val nameField = dialogView.findViewById<TextInputEditText>(R.id.favName)

        if (member != null) {
            plateField.setText(member.plate)
            nameField.setText(member.nickname.orEmpty())
        } else {
            plateField.setText(
                prefillPlate ?: normalizePlate(plateInput.text?.toString().orEmpty())
            )
        }

        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (member == null) R.string.add_plate else R.string.edit_plate)
            .setView(dialogView)
            .setPositiveButton(R.string.save) { _, _ ->
                val plate = normalizePlate(plateField.text?.toString().orEmpty())
                val name = nameField.text?.toString()?.trim().orEmpty()
                if (plate.isBlank()) {
                    Toast.makeText(requireContext(), R.string.error_no_plate, Toast.LENGTH_SHORT).show()
                } else {
                    saveFavorite(member, plate, name)
                }
            }
            .setNegativeButton(R.string.cancel, null)

        if (member != null) {
            builder.setNeutralButton(R.string.delete) { _, _ -> deleteFavorite(member) }
        }
        builder.show()
    }

    private fun saveFavorite(existing: Member?, plate: String, name: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (existing != null) {
                    if ((existing.plate == plate) && (existing.nickname.orEmpty() == name)) {
                        return@launch // nothing changed
                    }
                    // The API has no update: replace by remove + add.
                    api.removeFavorite(prefs.productId, existing.plate, existing.nickname)
                }
                api.addFavorite(prefs.productId, plate, name.ifBlank { null })
                // No longer needed as a local-only plate.
                prefs.savedPlates = prefs.savedPlates.filter { it != plate }
                Toast.makeText(requireContext(), R.string.favorite_saved, Toast.LENGTH_SHORT).show()
                vm.refreshRemoteData()
            } catch (_: AuthFailedException) {
                vm.reportSessionExpired()
            } catch (_: SessionExpiredException) {
                vm.reportSessionExpired()
            } catch (e: Exception) {
                Toast.makeText(requireContext(), e.message, Toast.LENGTH_LONG).show()
                vm.refreshRemoteData()
            }
        }
    }

    private fun deleteFavorite(member: Member) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                api.removeFavorite(prefs.productId, member.plate, member.nickname)
                Toast.makeText(requireContext(), R.string.favorite_deleted, Toast.LENGTH_SHORT).show()
                vm.refreshRemoteData()
            } catch (_: AuthFailedException) {
                vm.reportSessionExpired()
            } catch (_: SessionExpiredException) {
                vm.reportSessionExpired()
            } catch (e: Exception) {
                Toast.makeText(requireContext(), e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun renderState() {
        renderActiveSessions()
        val sessions = prefs.activeSessions
        val hasSessions = sessions.isNotEmpty()
        val details = appState.details

        statusText.text = when {
            (details?.fixedPlate != null) && details.fixedPlateActive ->
                getString(R.string.status_fixed_plate, details.fixedPlate)
            hasSessions -> resources.getQuantityString(R.plurals.status_active_count, sessions.size, sessions.size)
            else -> getString(R.string.status_idle)
        }
        toggleButton.setText(R.string.start_parking)
        plateInput.isEnabled = !isPermitProduct
        plateChipsScroll.isVisible = !isPermitProduct
        toggleButton.isVisible = !isPermitProduct
        endTimeRow.isVisible = !isPermitProduct

        endTimeLabel.text = if (selectedEndAt > 0L) {
            getString(R.string.ends_at, formatEndShort(selectedEndAt))
        } else {
            getString(R.string.set_end_time)
        }
        endTimeClear.isVisible = selectedEndAt > 0L

        startCountdownTicker()

        // MD3 tonal states: primary container while any session is active or
        // the permit's fixed plate is covered, neutral otherwise.
        val highlighted = hasSessions || details?.fixedPlateActive == true
        val cardBg = MaterialColors.getColor(
            statusCard,
            if (highlighted) com.google.android.material.R.attr.colorPrimaryContainer
            else com.google.android.material.R.attr.colorSurfaceContainerHighest,
        )
        val cardFg = MaterialColors.getColor(
            statusCard,
            if (highlighted) com.google.android.material.R.attr.colorOnPrimaryContainer
            else com.google.android.material.R.attr.colorOnSurface,
        )
        statusCard.setCardBackgroundColor(cardBg)
        statusText.setTextColor(cardFg)
        TextViewCompat.setCompoundDrawableTintList(statusText, ColorStateList.valueOf(cardFg))
        balanceText.setTextColor(
            if (highlighted) cardFg
            else MaterialColors.getColor(balanceText, com.google.android.material.R.attr.colorOnSurfaceVariant)
        )

        toggleButton.backgroundTintList = ColorStateList.valueOf(
            MaterialColors.getColor(toggleButton, androidx.appcompat.R.attr.colorPrimary)
        )
        toggleButton.setTextColor(
            MaterialColors.getColor(toggleButton, com.google.android.material.R.attr.colorOnPrimary)
        )
    }

    private fun setBusy(busy: Boolean) {
        isBusy = busy
        toggleButton.isEnabled = !busy
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        activeRows.forEach { (row, _) ->
            row.findViewById<MaterialButton>(R.id.sessionStopButton)?.isEnabled = !busy
        }
    }

    // --- Planned end time ---

    private fun showEndTimePicker() {
        DateTimePicker.show(this, R.string.set_end_time, selectedEndAt) { picked ->
            if (picked <= System.currentTimeMillis()) {
                Toast.makeText(requireContext(), R.string.error_past_time, Toast.LENGTH_LONG).show()
            } else {
                selectedEndAt = picked
                renderState()
            }
        }
    }

    /** "18:00" when the end is today, "EEE d MMM, HH:mm" otherwise. */
    private fun formatEndShort(endAtMillis: Long): String {
        val endDay = Calendar.getInstance().apply { timeInMillis = endAtMillis }
        val today = Calendar.getInstance()
        val sameDay = endDay[Calendar.YEAR] == today[Calendar.YEAR] &&
            endDay[Calendar.DAY_OF_YEAR] == today[Calendar.DAY_OF_YEAR]
        val pattern = if (sameDay) "HH:mm" else "EEE d MMM, HH:mm"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(endAtMillis))
    }

    private fun formatRemaining(millis: Long): String {
        val totalSeconds = millis / 1000L
        val days = totalSeconds / 86_400L
        val hours = (totalSeconds % 86_400L) / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            days > 0L -> "%dd %02d:%02d:%02d".format(Locale.ROOT, days, hours, minutes, seconds)
            hours > 0L -> "%d:%02d:%02d".format(Locale.ROOT, hours, minutes, seconds)
            else -> "%d:%02d".format(Locale.ROOT, minutes, seconds)
        }
    }

    private fun startCountdownTicker() {
        countdownJob?.cancel()
        if (activeRows.none { it.second.endAt > 0L }) return
        countdownJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                delay(1.seconds)
                activeRows.forEach { (row, session) -> updateSessionEnd(row, session) }
            }
        }
    }

    private companion object {
        const val KEY_SELECTED_END_AT = "selected_end_at"
    }
}
