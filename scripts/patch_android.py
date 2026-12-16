#!/usr/bin/env python3
"""cap add android + native/ 복사 이후에 실행하는 멱등 패치 스크립트.

하는 일:
1. AndroidManifest.xml에 권한(SYSTEM_ALERT_WINDOW, POST_NOTIFICATIONS)과
   접근성 서비스 선언을 삽입한다.
2. 생성된 MainActivity.java를 제거한다 (native의 MainActivity.kt와 중복 방지).
3. Kotlin 플러그인을 gradle에 추가한다 (Capacitor 기본 템플릿은 Java 전용).

여러 번 실행해도 결과가 같다.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
MAIN = ROOT / "android" / "app" / "src" / "main"
MANIFEST = MAIN / "AndroidManifest.xml"
APP_GRADLE = ROOT / "android" / "app" / "build.gradle"
ROOT_GRADLE = ROOT / "android" / "build.gradle"
KOTLIN_VERSION = "2.0.21"

PERMISSIONS = [
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.POST_NOTIFICATIONS",
]

SERVICE_XML = """
        <service
            android:name="com.depiy.agent.MonoAccessibilityService"
            android:exported="true"
            android:label="@string/accessibility_service_label"
            android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
            <intent-filter>
                <action android:name="android.accessibilityservice.AccessibilityService" />
            </intent-filter>
            <meta-data
                android:name="android.accessibilityservice"
                android:resource="@xml/accessibility_service_config" />
        </service>
"""


def patch_manifest() -> None:
    text = MANIFEST.read_text(encoding="utf-8")
    changed = False

    for perm in PERMISSIONS:
        if perm not in text:
            text = text.replace(
                "<application",
                f'<uses-permission android:name="{perm}" />\n\n    <application',
                1,
            )
            changed = True
            print(f"+ permission {perm}")

    if "MonoAccessibilityService" not in text:
        if "</application>" not in text:
            sys.exit("AndroidManifest.xml에서 </application>을 찾지 못했어요")
        text = text.replace("</application>", SERVICE_XML + "    </application>", 1)
        changed = True
        print("+ accessibility service")

    if changed:
        MANIFEST.write_text(text, encoding="utf-8")
    else:
        print("manifest: 이미 패치됨")


def remove_java_main_activity() -> None:
    java_file = MAIN / "java" / "com" / "depiy" / "agent" / "MainActivity.java"
    kt_file = MAIN / "java" / "com" / "depiy" / "agent" / "MainActivity.kt"
    if kt_file.exists() and java_file.exists():
        java_file.unlink()
        print("- MainActivity.java (MainActivity.kt와 중복)")
    elif not kt_file.exists():
        print("경고: MainActivity.kt가 없어요. native/ 복사가 먼저 됐는지 확인하세요.")


def patch_gradle() -> None:
    # 루트 build.gradle: kotlin gradle plugin classpath
    if ROOT_GRADLE.exists():
        text = ROOT_GRADLE.read_text(encoding="utf-8")
        if "kotlin-gradle-plugin" not in text:
            new_text, n = re.subn(
                r"(classpath\s+['\"]com\.android\.tools\.build:gradle:[^'\"]+['\"])",
                r"\1\n        classpath 'org.jetbrains.kotlin:kotlin-gradle-plugin:"
                + KOTLIN_VERSION
                + "'",
                text,
                count=1,
            )
            if n == 0:
                sys.exit("android/build.gradle에서 AGP classpath를 찾지 못했어요")
            ROOT_GRADLE.write_text(new_text, encoding="utf-8")
            print("+ kotlin-gradle-plugin classpath")
        else:
            print("root gradle: 이미 패치됨")

    # 앱 build.gradle: kotlin-android 플러그인 적용 + jvmTarget 정렬
    if APP_GRADLE.exists():
        text = APP_GRADLE.read_text(encoding="utf-8")
        changed = False
        if "org.jetbrains.kotlin.android" not in text:
            new_text, n = re.subn(
                r"(apply plugin:\s*['\"]com\.android\.application['\"])",
                r"\1\napply plugin: 'org.jetbrains.kotlin.android'",
                text,
                count=1,
            )
            if n == 0:
                sys.exit("android/app/build.gradle에서 com.android.application을 찾지 못했어요")
            text = new_text
            changed = True
            print("+ kotlin-android plugin")
        if "kotlinOptions" not in text:
            # Capacitor 7 템플릿은 Java 21이라 Kotlin jvmTarget도 21로 맞춘다.
            text += "\nandroid {\n    kotlinOptions {\n        jvmTarget = '21'\n    }\n}\n"
            changed = True
            print("+ kotlinOptions jvmTarget 21")
        if changed:
            APP_GRADLE.write_text(text, encoding="utf-8")
        else:
            print("app gradle: 이미 패치됨")


def main() -> None:
    if not MANIFEST.exists():
        sys.exit(f"{MANIFEST}가 없어요. npx cap add android를 먼저 실행하세요.")
    patch_manifest()
    remove_java_main_activity()
    patch_gradle()
    print("patch_android 완료")


if __name__ == "__main__":
    main()
