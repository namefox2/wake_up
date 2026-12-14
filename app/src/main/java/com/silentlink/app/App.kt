package com.silentlink.app

import android.app.Application
import com.google.firebase.database.FirebaseDatabase

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Firebase RTDB 오프라인 지속성: 앱이 오프라인일 때 발생한 변경사항을 재연결 시 수신
        FirebaseDatabase.getInstance().setPersistenceEnabled(true)
        CrashLogger.setup(this)
    }
}
