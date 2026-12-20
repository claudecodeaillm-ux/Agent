package com.depiy.agent

import android.os.Bundle
import com.getcapacitor.BridgeActivity

/**
 * Capacitor 기본 MainActivity 교체본.
 * 주의: cap add android가 만든 MainActivity.java와 중복되므로
 * scripts/patch_android.py가 .java 파일을 제거한다.
 */
class MainActivity : BridgeActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // 플러그인은 super.onCreate 전에 등록해야 한다 (Capacitor 공식 문서).
        registerPlugin(MonoPlugin::class.java)
        registerPlugin(MonoWakePlugin::class.java)
        registerPlugin(MonoBrowserPlugin::class.java)
        super.onCreate(savedInstanceState)
    }
}
