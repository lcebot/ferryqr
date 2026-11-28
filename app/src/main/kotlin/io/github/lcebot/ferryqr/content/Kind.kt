package io.github.lcebot.ferryqr.content

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import io.github.lcebot.ferryqr.R

data class Kind(@param:StringRes val label: Int, @param:DrawableRes val icon: Int)

/** The kind of a mini program code, read or only located, the one kind a code without content can be. */
val MINI_PROGRAM_KIND = Kind(R.string.kind_mini_program, R.drawable.ic_qr_code_scanner)

fun kindOf(payload: Payload): Kind = when (payload) {
    is WebPayload -> Kind(R.string.kind_link, R.drawable.ic_link)
    is SchemePayload -> Kind(R.string.kind_app_link, R.drawable.ic_apps)
    is FidoPayload -> Kind(R.string.kind_fido, R.drawable.ic_key)
    is EsimPayload -> Kind(R.string.kind_esim, R.drawable.ic_sim_card)
    is DppPayload -> Kind(R.string.kind_dpp, R.drawable.ic_wifi)
    is WifiPayload -> Kind(R.string.kind_wifi, R.drawable.ic_wifi)
    is ContactPayload -> Kind(R.string.kind_contact, R.drawable.ic_person_add)
    is EventPayload -> Kind(R.string.kind_event, R.drawable.ic_event)
    is TextPayload -> Kind(R.string.kind_text, R.drawable.ic_notes)
    is MiniProgramPayload -> MINI_PROGRAM_KIND
    is BoardingPassPayload -> Kind(R.string.kind_boarding_pass, R.drawable.ic_flight)
    is OtpPayload -> Kind(R.string.kind_otp, R.drawable.ic_password)
}
