package app.pocketpilot.approvals

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import app.pocketpilot.R
import app.pocketpilot.control.ControlOverlay
import app.pocketpilot.designsystem.copySensitive
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * "Copy code" on the sign-in notification: copies the code without opening anything over the browser. Refused while an
 * app is acting on the phone: it could tap this and paste the code into a sign-in it started itself.
 */
@AndroidEntryPoint
class CopyCodeReceiver : BroadcastReceiver() {
    @Inject lateinit var control: ControlOverlay

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (control.actedRecently) {
            Toast.makeText(context, R.string.approvals_code_not_copied, Toast.LENGTH_LONG).show()
        } else {
            copyPairingCode(context, intent.getStringExtra(EXTRA_CODE) ?: return)
        }
    }

    companion object {
        const val EXTRA_CODE = "code"
    }
}

/** Copies [code] for pasting in the browser, marked sensitive so keyboards and the copy preview hide it. */
internal fun copyPairingCode(
    context: Context,
    code: String,
) {
    copySensitive(context, context.getString(R.string.approvals_code_label), code)
    // Android 13 and later show their own message.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, R.string.approvals_code_copied, Toast.LENGTH_SHORT).show()
    }
}
