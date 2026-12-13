package com.issisx.filemanager

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Legacy entry point retained for manifest compatibility.
 * All Content & OCR Indexing, Neural Semantic Search, and Retrieval Diagnostics
 * are integrated natively into RecoveryActivity ("Index" view).
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, RecoveryActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("open_page", "Index")
        )
        finish()
    }
}
