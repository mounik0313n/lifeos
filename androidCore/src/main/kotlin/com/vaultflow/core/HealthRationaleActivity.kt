package com.vaultflow.core

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/**
 * Health Connect privacy rationale (required by Health Connect before it shows the permission dialog:
 * `ACTION_SHOW_PERMISSIONS_RATIONALE` and, on Android 14+, `VIEW_PERMISSION_USAGE` via an activity-alias
 * guarded by START_VIEW_PERMISSION_USAGE). Static text only: takes no input, reads no data, starts nothing.
 */
class HealthRationaleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        setContentView(
            TextView(this).apply {
                setPadding(pad, pad, pad, pad)
                textSize = 16f
                text = getString(R.string.health_rationale)
            },
        )
    }
}
