# hey mono 웨이크워드 (openWakeWord)

- 구조: MonoWakeService(ForegroundService, microphone 타입) -> AudioRecord 16kHz
  -> WakeWordEngine(onnxruntime-android): melspectrogram.onnx -> embedding_model.onnx
  -> 분류 모델. 감지 시 똑딱 소리 + 오버레이/앱 열기 + MonoWake 'wake' 이벤트.
- 모델 파일은 빌드 시 scripts/patch_android.py가 openWakeWord v0.5.1 릴리스에서
  받아 android assets/wake/에 넣는다. 사전학습 모델 라이선스 CC BY-NC-SA 4.0.
- 분류 모델은 커스텀 학습한 hey_mono.onnx (native/wake/hey_mono.onnx.b64를
  빌드 시 디코딩). WakeWordEngine이 hey_jarvis보다 우선 사용한다.

## 입력 규격 (중요 — openWakeWord v0.5.1 공식과 동일)
- 16kHz mono, 프레임 1280 샘플(80ms), lookback 480 샘플 → mel 입력 1760 샘플.
- **melspectrogram.onnx 입력은 16-bit PCM 범위(float, ±32768)다.**
  공식 `_get_melspectrogram`은 `dtype != int16` 이면 ValueError를 내고, int16 → float32로
  캐스팅한 값(±32768)을 그대로 넣는다. `pcm / 32768f`(-1..1)로 정규화해 넣으면
  스펙트럼이 정확히 −90.31dB 이동한다(mel 출력 오프셋 차이로 실측 확인).
  이 앱의 이전 코드는 `pcm[it] / 32768f` 를 넣고 있었다 → int16 범위 float 로 수정.
  (hey_mono / hey_jarvis 모두 이 모델에서는 LayerNorm·특징 정규화 덕에 스케일 이동에도
   점수가 거의 같게 나왔지만(합성음 실측 max 1.000 vs 0.999), 공식 규격과 맞추고
   다른 openWakeWord 모델을 붙여도 되도록 바로잡았다.)
- mel 출력 변환 `x/10 + 2` (공식 `melspec_transform`과 동일), 최근 76 mel 프레임 [1,76,32,1]
  → embedding 96 dims, 80ms마다 1개, 최근 16 embedding [1,16,96] → score 0..1.

## 실기기에서 'hey mono'가 안 되던 원인과 수정 (2026-12-19)
1. **설정 기본값 OFF**: `mono_wake_on` localStorage 값이 없으면 웨이크워드 서비스가 아예
   시작되지 않았다(설정 → 에이전트에서 스위치를 켜야만 동작). → 앱 첫 실행부터 기본 ON
   (사용자가 명시적으로 끈 경우(`"0"`)만 OFF 유지).
2. **오버레이 권한 설정 화면과 마이크 FGS 시작 레이스**: `MonoWakePlugin.startListening`이
   `MonoOverlay.requestPermission(context)`(시스템 설정 화면으로 이동)를 먼저 호출하고
   곧바로 `startForegroundService`를 호출했다. Android 14+ (targetSdk 35)는 마이크 타입
   FGS를 while-in-use(포그라운드)일 때만 `startForeground`할 수 있어, 설정 화면이 앞으로
   나온 뒤 서비스가 `startForeground(..., FOREGROUND_SERVICE_TYPE_MICROPHONE)`에서
   SecurityException으로 죽을 수 있었다. → 서비스를 먼저 시작하고(WAKE_ON 액션),
   오버레이 권한 설정 화면은 350ms 뒤에 연다. `startForeground` 예외도 잡아 JS에 오류 전달.
3. **조용한 서비스 사망**: `listenLoop`이 AudioRecord 시작 실패·read 오류·모델 예외를
   모두 삼키고 `stopSelf()`로 끝나 버려, JS는 `{ok:true}`를 받은 뒤에도 상태를
   "듣는 중"으로 표시했다. → 레코더 열기 실패/읽기 오류 시 재시도(마이크를 다른 앱이
   쓸 수 있으므로), VOICE_RECOGNITION 실패·디지털 무음(4초) 시 MIC 소스로 자동 전환,
   오류를 `wakeError` 이벤트 + `wakeStatus()`로 JS에 노출.
4. **감지 이벤트 유실(오버레이 단발 청취)**: 감지 후 `MonoOverlay.show()`가
   showing=true가 되면 `MonoWakePlugin.onWake`가 JS 'wake' 이벤트를 보내지 않았고,
   오버레이의 SpeechRecognizer는 단발이라 ERROR_AUDIO/NO_MATCH 한 번이면 그냥 닫혔다
   → JS는 wake를 영영 모름(패널·연속 청취로 이어지지 않음). 게다가 오버레이 인식기를
   웨이크 AudioRecord가 아직 마이크를 놓기 전에 바로 시작하는 레이스도 있었다.
   → 오버레이: 220ms 뒤 인식 시작(레코드 해제 대기), 무음/오류 시 최대 4회 재시도,
   끝내 못 들으면 `onIdle`로 JS에 wake 이벤트(빈 명령) + 메인 액티비티를 앞으로.
   명령을 들으면 `onCommand` → 앱을 앞으로 가져오고 wake(+명령) 전달.
5. **임계값**: 0.5 단일 프레임 → 실제 목소리(한국어 억양 "헤이 모노") 여유를 위해
   `≥0.35 2프레임 연속` 또는 `≥0.6` 즉시 감지(헷갈리는 구절 TTS 실측 0.02 미만),
   감지 후 2.5초 디바운스.
6. **포그라운드 서비스 유지**: WAKE_LOCK(partial) 추가, 알림에 "끄기" 액션.
7. **연속 청취와의 관계**: 연속 음성 청취/화면 조작 중에는 마이크를 양보(micYielded)해
   웨이크워드가 잠시 쉽고, '그만' 등으로 연속 청취가 끝나면 토글이 켜져 있는 한
   자동으로 웨이크워드로 복귀한다. 화면 조작 세션이 끝날 때도 펌프가 서비스를 쓰고
   있으면 서비스가 유지된다.

검증(합성 Google TTS, JVM 에서 실제 WakeWordEngine.kt + onnxruntime 1.20 실행):
- "hey mono"(영어 TTS) int16 스케일 max 1.0000, "헤이 모노"(한국어 TTS) 0.9871,
  "hey momo" 0.0015. hey_jarvis 로 교체 시 "hey jarvis" 0.9979.
- Python 으로는 위 신호를 0dB ~ −40dB 감쇠·노이즈 추가에서도 ≥0.85 유지 확인.

## hey mono 모델 학습 (wake-train/)
- piper-tts 합성 음성(libritts_r 904화자 등)으로 긍정/부정 샘플 생성,
  하드 네거티브 마이닝 후 MLP 분류기 학습. 자세한 건 wake-train/README.md.
- 학습 특징 추출(wake-train/features.py, gen_data.py)도 위 int16 스케일 규격으로 통일.
- 검증(합성 음성, 화자 분리): 스트리밍 감지 54/60, 헷갈리는 구절 오탐 2/80,
  일반 문장 0/40, 핑크 노이즈 60초 오탐 0.
- 한계: 합성 음성 학습이라 실제 목소리/한국어 발음에서는 성능이 다를 수 있다.
  실기기 확인 필요. melspectrogram.onnx는 배치 크기에 따라 결과가 달라져서
  학습 데이터도 프레임 단위 추론으로 추출해야 한다 (gen_data.py 참고).
  → 실기기에서 점수가 낮게 나오면 `wakeStatus()`의 lastScore 로그(설정 화면에도 표시)와
     `wake-train/verify_pipeline.py` 로 실제 녹음 PCM 을 점검해 임계값을 조정한다.

## 오프라인 음성 인식(Sherpa-ONNX) · 오픈소스 음악 인식 · 접근성 자동 캡처 (2026-12-20 추가)

### 1) 노래·영상이 멈추지 않는 무제한 오프라인 음성 인식
- **엔진**: `k2-fsa/sherpa-onnx` 2.0.4 Android AAR(정적 링크 ONNX Runtime 판, arm64-v8a) +
  Whisper-tiny int8 다국어 모델(한국어+영어, encoder 12.9MB + decoder 89.9MB + tokens 0.8MB).
  빌드 시 `scripts/patch_android.py` 가 GitHub Releases 에서 받아 `~/.cache/mono-sherpa` 에 캐시(CI: actions/cache)하고
  AAR 은 `android/app/libs/`, 모델은 `android/app/src/main/assets/sherpa/whisper-tiny/` 에 넣는다.
- **오디오 포커스 없음**: `OfflineSpeechCapture` 가 `AudioRecord` 로 마이크를 직접 읽는다.
  `requestAudioFocus` 를 절대 부르지 않아 유튜브·음악 재생이 계속된다. (기본 SpeechRecognizer 는 포커스를 가져가 멈춤)
  음성 명령 모드에서는 `AcousticEchoCanceler` 를 지원 기기에서 켠다.
- **발화 구간 검출**: `VoiceVad`(순수 Kotlin, JVM 테스트 가능)가 20ms 프레임 RMS 로 문턱(배경 소음 추정×3.2, 최소 160)을 정하고
  말이 끝나면(700ms 침묵) 또는 12초에 도달하면 모아 둔 샘플을 Whisper 로 인식한다. 발화 중에는 ~0.8초 간격으로 부분결과도 보낸다.
- **연결**: `MonoWakePlugin.startContinuousListening`(연속 듣기), `listenOnce`(마이크 버튼), `MonoOverlay`(웨이크 명령)가
  모두 오프라인 Sherpa 를 기본으로 쓰고, 기존 `micYielded` 양보/복귀 구조를 그대로 탄다.
  설정 → 에이전트의 **음성 인식 엔진: 오프라인 / 시스템** 토글로 기존 SpeechRecognizer 로 되돌릴 수 있다
  (`setSpeechEngine({engine:"sherpa"|"system"})`, `speechStatus()`). 모델이 없으면 자동으로 시스템으로 폴백.
- **검증**: JVM 단위 테스트(`SherpaWhisperTest`)로 같은 int8 모델을 불러
  `지금 나오는 노래 알려줘`, `이 노래 뭐야`, `what song is playing right now?`, `play some music on youtube` 4개 WAV 를 정확히 인식 확인.
  (안드로이드의 `SherpaWhisper.kt` 는 AAR Kotlin API 로 컴파일·패키징되며 단위 테스트는 JVM jar 의 Java builder API 로 같은 모델을 돌린다)

### 2) 오픈소스 방식 무료 음악 제목 인식 (SongRec/ShazamIO 지문)
- `ShazamSignature.kt`: 16kHz mono PCM → 2048창·128홉 스펙트로그램(FFT 2048) → 주파수/시간 피크 확산 →
  국소 최대 피크 → 4개 대역(250~520, 520~1450, 1450~3500, 3500~5500Hz) → Shazam v1 signature 바이너리
  (magic `0xCAFE2580`/`0x94119C00`, CRC-32, size, TLV 밴드, 0xFF 절대 pass 마커, `data:audio/vnd.shazam.sig;base64,...`).
  SongRec 공식 Python 구현과 같은 PCM 에서 **바이트까지 동일**(sha256 일치)함을 단위 테스트로 고정.
- `ShazamClient.kt`: `https://amp.shazam.com/discovery/v5/ko/KR/android/-/tag/{uuid1}/{uuid2}` 로 POST(SongRec/ShazamIO 와 같은 헤더·본문)
  → `matches`/`track.title`/`subtitle`(가수)/`images.coverart`/`sections`(앨범·발매)/`genres`/`url` 파싱. 미인식·HTTP 오류·네트워크 오류는 한국어 안내 문구.
  비공식 엔드포인트라 실패 시 "노래를 찾지 못했어요…" 등으로 안내한다.
- `MonoMusicRecognizer.kt`: `AudioRecord(MIC)` 로 12초 녹음(오디오 포커스 없음·AEC 끔 → 재생 중 음악을 그대로 받음), `micYielded` 로 웨이크워드 마이크 양보.
  결과는 Capacitor `MonoWake.recognizeMusic()` → 웹 `window.MonoMusic` / 채팅 도구 `recognize_music` / 음성 명령
  ("이 노래 뭐야", "지금 나오는 노래 알려줘" — 모델 호출 없이 즉시 인식) / 설정 카드의 **🎵 이 노래 뭐야** 버튼에서 쓴다.
- **실측**: 실제 곡 미리듣기 12초 PCM(NewJeans 'Super Shy')으로 Kotlin 지문기를 돌려 실 Shazam 서버에서
  `Super Shy — 뉴진스 (앨범: NewJeans 'Super Shy' - Single, 발매: 2023, 장르: K-Pop)` 로 인식됨을 확인(로컬 E2E 테스트, CI 에서는 네트워크 의존이라 건너뜀).
- 참고: 모델·AAR·테스트용 WAV/PCM 픽스처는 빌드 캐시/저장소 `native/test` 에 있고 모델은 저장소에 커밋하지 않는다.

### 3) 접근성 자동 화면 캡처 (MediaProjection "화면 공유" 팝업 제거)
- `accessibility_service_config.xml` 에 `android:canTakeScreenshot="true"` 추가.
- `MonoAccessibilityService.captureScreenshot()`: Android 11+ `takeScreenshot(Display.DEFAULT_DISPLAY, ...)` →
  `HardwareBuffer` → `Bitmap.wrapHardwareBuffer` → 소프트웨어 비트맵 복사 → 540px 폭 리사이즈 → JPEG 65% → base64.
  호출 간격 제한(`ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`)이면 1.1초 뒤 최대 2회 재시도.
- `MonoPlugin.requestScreenCapture()`: 접근성 서비스가 연결돼 있고 API 30+ 이면 **MediaProjection 동의 팝업을 띄우지 않고**
  즉시 `{ok:true, mode:"accessibility"}` 반환. `captureScreenshot()` 도 접근성 `takeScreenshot` 을 우선 사용하고
  실패 시 MediaProjection 이 이미 떠 있을 때만 그쪽으로 폴백, 없으면 `{ok:false, reason:"screenshot_failed", error}`.
  `sessionStatus()` 에 `screenshot`, `captureMode`, `mediaProjection` 추가.
- 웹 화면 조작 패널: `sessionStatus.screenshot===true` 이면 "자동 캡처 ✓ (팝업 없음)" 로 표시하고
  세션 시작 시 `requestScreenCapture` 를 호출하지 않는다. 접근성 서비스가 없거나 Android 10 이하일 때만 기존 MediaProjection 경로.
- **사용법**: APK 설치 후 접근성 권한(모노드피 켜기)을 한 번만 켜 두면, 매번 "화면 공유" 팝업을 누를 필요가 없다.
