package com.example

import android.app.Application
import com.example.ai.ensureFirebaseInitialized

class TranslatorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ensureFirebaseInitialized(this)
    }
}
