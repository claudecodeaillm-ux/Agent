# hey mono 웨이크워드 (openWakeWord)

- 구조: MonoWakeService(ForegroundService, microphone 타입) -> AudioRecord 16kHz
  -> WakeWordEngine(onnxruntime-android): melspectrogram.onnx -> embedding_model.onnx
  -> 분류 모델. 감지 시 똑딱 소리 + 오버레이/앱 열기 + MonoWake 'wake' 이벤트.
- 모델 파일은 빌드 시 scripts/patch_android.py가 openWakeWord v0.5.1 릴리스에서
  받아 android assets/wake/에 넣는다. 사전학습 모델 라이선스 CC BY-NC-SA 4.0.
- 분류 모델은 커스텀 학습한 hey_mono.onnx (native/wake/hey_mono.onnx.b64를
  빌드 시 디코딩). WakeWordEngine이 hey_jarvis보다 우선 사용한다.

## 오버레이 UI (MonoOverlay.kt)
- 감지 시 다른 앱 위에: 상단 Dynamic Island 알약(검은 배경, 부엉이, 파형,
  상태 텍스트), 화면 가장자리 주황 글로우 테두리, 가운데 부엉이 플로팅.
- SpeechRecognizer로 명령을 듣고 MonoWake 'wake' 이벤트(command 포함)로
  앱에 전달한 뒤 몇 초 후 사라진다. 알약 탭하면 닫힌다.
- SYSTEM_ALERT_WINDOW 권한 필요. 웨이크워드 시작 시 권한이 없으면 설정
  화면을 열어 안내한다. JS: MonoWake.overlayStatus/requestOverlay/showOverlay.
- 권한이 없으면 기존처럼 앱을 앞으로 가져온다.

## hey mono 모델 학습 (wake-train/)
- piper-tts 합성 음성(libritts_r 904화자 등)으로 긍정/부정 샘플 생성,
  하드 네거티브 마이닝 후 MLP 분류기 학습. 자세한 건 wake-train/README.md.
- 검증(합성 음성, 화자 분리): 스트리밍 감지 54/60, 헷갈리는 구절 오탐 2/80,
  일반 문장 0/40, 핑크 노이즈 60초 오탐 0.
- 한계: 합성 음성 학습이라 실제 목소리/한국어 발음에서는 성능이 다를 수 있다.
  실기기 확인 필요. melspectrogram.onnx는 배치 크기에 따라 결과가 달라져서
  학습 데이터도 프레임 단위 추론으로 추출해야 한다 (gen_data.py 참고).
