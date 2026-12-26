package com.example.app

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build

class ChosenAppReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val comp: ComponentName? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT, ComponentName::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT)
        }
        comp?.packageName?.let { pkg ->
            context.getSharedPreferences("agentm_prefs", Context.MODE_PRIVATE)
                .edit().putString("saved_file_manager_pkg", pkg).apply()
        }
    }
}
