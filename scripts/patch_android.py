#!/usr/bin/env python3
"""cap add android + native/ 복사 이후에 실행하는 멱등 패치 스크립트.

하는 일:
1. AndroidManifest.xml에 권한(SYSTEM_ALERT_WINDOW, POST_NOTIFICATIONS)과
   접근성 서비스 선언을 삽입하고, 전용 서버(http://공인IP:8787) 연결을 위해
   usesCleartextTraffic을 켠다. (안드로이드 9+는 기본으로 http를 막는다.)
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
    # 현재 위치 기반 날씨(첫 요청 때 1회 허용 팝업)
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.ACCESS_FINE_LOCATION",
    # 'hey mono' 웨이크워드/음성 명령용 마이크
    "android.permission.RECORD_AUDIO",
    "android.permission.MODIFY_AUDIO_SETTINGS",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_MICROPHONE",
    # 화면 조작 연속 실행(백그라운드 펌프) 중 CPU 잠을 방지
    "android.permission.WAKE_LOCK",
    # 화면 조작 세션 MediaProjection 캡처
    "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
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

# Android 11+ (targetSdk 30+)에서 SpeechRecognizer를 쓰려면 이 쿼리가 없으면
# isRecognitionAvailable()이 false를 돌려주고 음성 인식(hey mono 명령 청취, 마이크 버튼)이 막힌다.
# MAIN/LAUNCHER 쿼리가 없으면 PackageManager.queryIntentActivities 가 설치된 앱 목록을
# 못 돌려줘 launchApp(앱 이름으로 바로 실행)이 '설정'·'카메라' 같은 앱을 못 찾는다.
LAUNCHER_QUERY_XML = """        <intent>
            <action android:name="android.intent.action.MAIN" />
            <category android:name="android.intent.category.LAUNCHER" />
        </intent>
"""

QUERIES_XML = """    <queries>
        <intent>
            <action android:name="android.speech.RecognitionService" />
        </intent>
""" + LAUNCHER_QUERY_XML + "    </queries>\n\n"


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

    # 전용 리눅스 서버는 http://공인IP:8787 로 붙는다. 안드로이드 9+는
    # cleartext(http)를 기본 차단하므로 매니페스트에서 허용해야 연결된다.
    if "usesCleartextTraffic" not in text:
        text = text.replace(
            "<application",
            '<application\n        android:usesCleartextTraffic="true"',
            1,
        )
        changed = True
        print("+ usesCleartextTraffic")

    if "MonoAccessibilityService" not in text:
        if "</application>" not in text:
            sys.exit("AndroidManifest.xml에서 </application>을 찾지 못했어요")
        text = text.replace("</application>", SERVICE_XML + "    </application>", 1)
        changed = True
        print("+ accessibility service")

    queries_match = re.search(r"<queries>.*?</queries>", text, re.S)
    if queries_match is None or "android.speech.RecognitionService" not in queries_match.group(0):
        if queries_match is None:
            text = text.replace("<application", QUERIES_XML + "    <application", 1)
            changed = True
            print("+ queries (android.speech.RecognitionService, MAIN/LAUNCHER)")
        else:
            # 기존 <queries> 블록에 음성 인식 쿼리 추가
            block = queries_match.group(0)
            new_block = block.replace(
                "</queries>",
                '    <intent>\n            <action android:name="android.speech.RecognitionService" />\n        </intent>\n    </queries>',
                1,
            )
            text = text[:queries_match.start()] + new_block + text[queries_match.end():]
            changed = True
            print("+ queries (android.speech.RecognitionService)")
    # 앱 목록 쿼리(MAIN/LAUNCHER): <queries> 안에 있어야만 launchApp 이 설치 앱을 찾는다.
    # (앱 본문의 MAIN 액티비티 인텐트 필터와 문자열이 겹치므로 반드시 <queries> 블록 안에서만 확인)
    queries_match = re.search(r"<queries>.*?</queries>", text, re.S)
    if queries_match is not None and "android.intent.action.MAIN" not in queries_match.group(0):
        block = queries_match.group(0)
        new_block = block.replace("</queries>", LAUNCHER_QUERY_XML + "    </queries>", 1)
        text = text[:queries_match.start()] + new_block + text[queries_match.end():]
        changed = True
        print("+ queries (MAIN/LAUNCHER)")

    if changed:
        MANIFEST.write_text(text, encoding="utf-8")
    else:
        print("manifest: 이미 패치됨")


def apply_resources() -> None:
    """native/res 의 아이콘·핀 커서·xml 을 res 폴더에 덮어쓴다(멱등)."""
    import shutil
    src = ROOT / "native" / "res"
    dst = MAIN / "res"
    if not src.exists():
        print("경고: native/res 가 없어요")
        return
    n = 0
    for p in src.rglob("*"):
        if p.is_file():
            rel = p.relative_to(src)
            out = dst / rel
            out.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(p, out)
            n += 1
    print(f"+ resources {n}개 덮어씀 (앱 아이콘·핀 커서 포함)")


def remove_java_main_activity() -> None:
    java_file = MAIN / "java" / "com" / "depiy" / "agent" / "MainActivity.java"
    kt_file = MAIN / "java" / "com" / "depiy" / "agent" / "MainActivity.kt"
    if kt_file.exists() and java_file.exists():
        java_file.unlink()
        print("- MainActivity.java (MainActivity.kt와 중복)")
    elif not kt_file.exists():
        print("경고: MainActivity.kt가 없어요. native/ 복사가 먼저 됐는지 확인하세요.")


WAKE_SERVICE_XML = """
        <service
            android:name="com.depiy.agent.MonoWakeService"
            android:exported="false"
            android:foregroundServiceType="microphone" />
"""


CAPTURE_SERVICE_XML = """
        <service
            android:name="com.depiy.agent.MonoScreenCaptureService"
            android:exported="false"
            android:foregroundServiceType="mediaProjection" />
"""


def patch_wake_service() -> None:
    text = MANIFEST.read_text(encoding="utf-8")
    changed = False
    if "MonoWakeService" not in text:
        text = text.replace("</application>", WAKE_SERVICE_XML + "    </application>", 1)
        changed = True
        print("+ MonoWakeService 선언")
    if "MonoScreenCaptureService" not in text:
        text = text.replace("</application>", CAPTURE_SERVICE_XML + "    </application>", 1)
        changed = True
        print("+ MonoScreenCaptureService 선언")
    if changed:
        MANIFEST.write_text(text, encoding="utf-8")


def download_wake_models() -> None:
    """openWakeWord ONNX 모델을 릴리스에서 받아 assets/wake에 넣는다."""
    import urllib.request
    base = "https://github.com/dscripka/openWakeWord/releases/download/v0.5.1/"
    dest = MAIN / "assets" / "wake"
    dest.mkdir(parents=True, exist_ok=True)
    for name in ["melspectrogram.onnx", "embedding_model.onnx", "hey_jarvis_v0.1.onnx"]:
        f = dest / name
        if f.exists() and f.stat().st_size > 100000:
            print(f"wake model 이미 있음 {name}")
            continue
        urllib.request.urlretrieve(base + name, f)
        print(f"+ wake model {name} ({f.stat().st_size} bytes)")
    # hey mono 커스텀 모델: 저장소의 native/wake/hey_mono.onnx.b64를 디코딩
    import base64
    src = ROOT / "native" / "wake" / "hey_mono.onnx.b64"
    dst = dest / "hey_mono.onnx"
    if src.exists():
        dst.write_bytes(base64.b64decode(src.read_text(encoding="utf-8")))
        print(f"+ wake model hey_mono.onnx ({dst.stat().st_size} bytes, 커스텀)")
    else:
        print("hey_mono.onnx.b64 없음: hey_jarvis 폴백 사용")


SHERPA_VERSION = "2.0.4"
# ONNX Runtime 을 내부에 정적 링크한 AAR 을 쓴다.
# (동적 AAR 은 arm64-v8a/libonnxruntime.so 를 들어 있는데, 웨이크워드용
#  com.microsoft.onnxruntime:onnxruntime-android:1.20.0 의 같은 이름 라이브러리와 충돌한다)
SHERPA_AAR_URL = (
    f"https://github.com/k2-fsa/sherpa-onnx/releases/download/v{SHERPA_VERSION}/"
    f"sherpa-onnx-static-link-onnxruntime-{SHERPA_VERSION}.aar"
)
SHERPA_JVM_JAR_URL = (
    f"https://github.com/k2-fsa/sherpa-onnx/releases/download/v{SHERPA_VERSION}/"
    f"sherpa-onnx-jvm-{SHERPA_VERSION}.jar"
)
SHERPA_NATIVE_JAR_URL = (
    f"https://github.com/k2-fsa/sherpa-onnx/releases/download/v{SHERPA_VERSION}/"
    f"sherpa-onnx-native-lib-linux-x64-{SHERPA_VERSION}.jar"
)
# Whisper-tiny 다국어(한국어+영어) int8 모델 — 약 103MB (encoder 12.9MB + decoder 89.9MB + tokens 0.8MB)
WHISPER_TINY_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    "sherpa-onnx-whisper-tiny.tar.bz2"
)
WHISPER_TINY_FILES = ["tiny-encoder.int8.onnx", "tiny-decoder.int8.onnx", "tiny-tokens.txt"]
WHISPER_TINY_MIN_SIZE = {
    "tiny-encoder.int8.onnx": 12_000_000,
    "tiny-decoder.int8.onnx": 85_000_000,
    "tiny-tokens.txt": 700_000,
}


def _sherpa_cache_dir() -> pathlib.Path:
    import os
    d = os.environ.get("MONO_SHERPA_CACHE") or os.environ.get("SHERPA_CACHE") or os.path.expanduser("~/.cache/mono-sherpa")
    p = pathlib.Path(d)
    p.mkdir(parents=True, exist_ok=True)
    return p


def _fetch(url: str, dest: pathlib.Path, min_size: int) -> None:
    import urllib.request
    if dest.exists() and dest.stat().st_size >= min_size:
        print(f"sherpa cache hit: {dest.name} ({dest.stat().st_size} bytes)")
        return
    tmp = dest.with_suffix(dest.suffix + ".part")
    print(f"+ downloading {url} -> {dest}")
    urllib.request.urlretrieve(url, tmp)
    if tmp.stat().st_size < min_size:
        tmp.unlink(missing_ok=True)
        raise RuntimeError(f"download too small: {dest.name} ({min_size} bytes expected)")
    tmp.replace(dest)
    print(f"+ downloaded {dest.name} ({dest.stat().st_size} bytes)")


def _ensure_whisper_model(cache: pathlib.Path) -> pathlib.Path:
    """Whisper-tiny int8 모델 3개를 캐시에 푼다(tar.bz2 → 파일 3개, 끝나면 tar 삭제)."""
    import tarfile
    import shutil
    model_dir = cache / "whisper-tiny"
    model_dir.mkdir(parents=True, exist_ok=True)
    if all((model_dir / n).exists() and (model_dir / n).stat().st_size >= WHISPER_TINY_MIN_SIZE[n] for n in WHISPER_TINY_FILES):
        print(f"sherpa cache hit: whisper-tiny ({sum((model_dir / n).stat().st_size for n in WHISPER_TINY_FILES)} bytes)")
        return model_dir
    tar_path = cache / "sherpa-onnx-whisper-tiny.tar.bz2"
    _fetch(WHISPER_TINY_URL, tar_path, 100_000_000)
    print("+ extracting whisper-tiny model files...")
    found = set()
    with tarfile.open(tar_path, "r:bz2") as tf:
        for member in tf:
            base = pathlib.Path(member.name).name
            if base in WHISPER_TINY_FILES and member.isfile():
                src = tf.extractfile(member)
                if src is None:
                    continue
                out_tmp = model_dir / (base + ".part")
                with open(out_tmp, "wb") as f:
                    shutil.copyfileobj(src, f)
                out_tmp.replace(model_dir / base)
                found.add(base)
    missing = [n for n in WHISPER_TINY_FILES if n not in found]
    if missing:
        raise RuntimeError(f"whisper model files missing in archive: {missing}")
    for n in WHISPER_TINY_FILES:
        if (model_dir / n).stat().st_size < WHISPER_TINY_MIN_SIZE[n]:
            raise RuntimeError(f"whisper model file too small: {n}")
    tar_path.unlink(missing_ok=True)
    print("+ whisper-tiny extracted: " + ", ".join(f"{n}={ (model_dir / n).stat().st_size }" for n in WHISPER_TINY_FILES))
    return model_dir


def download_sherpa() -> None:
    """Sherpa-ONNX Android AAR + Whisper-tiny 모델을 준비한다.

    - AAR/JVM jar 는 ~/.cache/mono-sherpa 에 캐시(CI: actions/cache)하고
      android/app/libs, android/app/testLibs 로 복사한다.
    - 모델은 assets/sherpa/whisper-tiny 로 복사해 APK 에 포함한다.
    """
    import shutil
    cache = _sherpa_cache_dir()
    aar = cache / f"sherpa-onnx-static-link-onnxruntime-{SHERPA_VERSION}.aar"
    _fetch(SHERPA_AAR_URL, aar, 35_000_000)
    libs = ROOT / "android" / "app" / "libs"
    libs.mkdir(parents=True, exist_ok=True)
    dest_aar = libs / f"sherpa-onnx-{SHERPA_VERSION}.aar"
    shutil.copyfile(aar, dest_aar)
    print(f"+ app/libs/{dest_aar.name} ({dest_aar.stat().st_size} bytes, static onnxruntime)")

    # JVM 단위 테스트용(리눅스 x64 네이티브가 들어 있는 jar) — APK 에는 들어가지 않는다(testLibs).
    test_libs = ROOT / "android" / "app" / "testLibs"
    test_libs.mkdir(parents=True, exist_ok=True)
    jvm_jar = cache / f"sherpa-onnx-jvm-{SHERPA_VERSION}.jar"
    native_jar = cache / f"sherpa-onnx-native-lib-linux-x64-{SHERPA_VERSION}.jar"
    _fetch(SHERPA_JVM_JAR_URL, jvm_jar, 100_000)
    _fetch(SHERPA_NATIVE_JAR_URL, native_jar, 8_000_000)
    shutil.copyfile(jvm_jar, test_libs / jvm_jar.name)
    shutil.copyfile(native_jar, test_libs / native_jar.name)
    print(f"+ app/testLibs/{jvm_jar.name}, {native_jar.name}")

    model_dir = _ensure_whisper_model(cache)
    dest = MAIN / "assets" / "sherpa" / "whisper-tiny"
    dest.mkdir(parents=True, exist_ok=True)
    for name in WHISPER_TINY_FILES:
        src = model_dir / name
        dst = dest / name
        if dst.exists() and dst.stat().st_size == src.stat().st_size:
            print(f"assets whisper model 이미 있음 {name}")
            continue
        shutil.copyfile(src, dst)
        print(f"+ assets/sherpa/whisper-tiny/{name} ({dst.stat().st_size} bytes)")


def copy_unit_tests() -> None:
    """native/test 의 Kotlin 단위 테스트와 WAV 샘플을 android/app/src/test 로 복사한다."""
    import shutil
    src_root = ROOT / "native" / "test"
    if not src_root.exists():
        print("native/test 없음: 단위 테스트 건너뜀")
        return
    dst_root = ROOT / "android" / "app" / "src" / "test"
    n = 0
    for p in src_root.rglob("*"):
        if p.is_file():
            rel = p.relative_to(src_root)
            out = dst_root / rel
            out.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(p, out)
            n += 1
    print(f"+ unit tests {n}개 복사 (android/app/src/test)")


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
        if "onnxruntime-android" not in text:
            text += "\ndependencies {\n    implementation 'com.microsoft.onnxruntime:onnxruntime-android:1.20.0'\n}\n"
            changed = True
            print("+ onnxruntime-android 의존성")
        if "sherpa-onnx-" not in text:
            # AAR 은 app/libs 에, JVM 테스트용 jar 는 app/testLibs 에 둔다(APK 에 jar 포함 안 됨)
            text += (
                "\ndependencies {\n"
                "    implementation(name: 'sherpa-onnx-" + SHERPA_VERSION + "', ext: 'aar')\n"
                "    testImplementation fileTree(dir: 'testLibs', include: ['*.jar'])\n"
                "}\n"
            )
            changed = True
            print("+ sherpa-onnx AAR / JVM test jars 의존성")
        if "abiFilters" not in text:
            # sherpa-onnx AAR 은 4개 ABI 를 모두 들고 있다. 실제 기기(arm64)만 남겨 APK 를 가볍게.
            text += "\nandroid {\n    defaultConfig {\n        ndk {\n            abiFilters 'arm64-v8a'\n        }\n    }\n}\n"
            changed = True
            print("+ abiFilters arm64-v8a")
        if "pickFirsts" not in text:
            # x86 용 libonnxruntime.so 는 sherpa AAR(정적 링크판이 x86 만 동적)과
            # onnxruntime-android 1.20 둘 다 들어 있지만, abiFilters 로 arm64-v8a 만 패키징되므로
            # 병합 단계의 중복 오류만 피한다.
            text += (
                "\nandroid {\n    packagingOptions {\n        jniLibs {\n"
                "            pickFirsts += ['lib/x86/libonnxruntime.so']\n"
                "        }\n    }\n}\n"
            )
            changed = True
            print("+ packagingOptions pickFirsts x86 libonnxruntime")
        if changed:
            APP_GRADLE.write_text(text, encoding="utf-8")
        else:
            print("app gradle: 이미 패치됨")


def main() -> None:
    if not MANIFEST.exists():
        sys.exit(f"{MANIFEST}가 없어요. npx cap add android를 먼저 실행하세요.")
    patch_manifest()
    apply_resources()
    patch_wake_service()
    download_wake_models()
    download_sherpa()
    copy_unit_tests()
    remove_java_main_activity()
    patch_gradle()
    print("patch_android 완료")


if __name__ == "__main__":
    main()
