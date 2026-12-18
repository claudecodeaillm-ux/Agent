# hey mono 웨이크워드 (openWakeWord)

- 구조: MonoWakeService(ForegroundService, microphone 타입) -> AudioRecord 16kHz
  -> WakeWordEngine(onnxruntime-android): melspectrogram.onnx -> embedding_model.onnx
  -> 분류 모델. 감지 시 똑딱 소리 + 앱 열기 + MonoWake 'wake' 이벤트.
- 모델 파일은 빌드 시 scripts/patch_android.py가 openWakeWord v0.5.1 릴리스에서
  받아 android assets/wake/에 넣는다. 사전학습 모델 라이선스 CC BY-NC-SA 4.0.
- 현재 분류 모델은 hey_jarvis_v0.1.onnx라 "hey jarvis"에 반응한다.

## 남은 단계: hey mono 커스텀 모델 학습
1. openWakeWord 학습 노트북(automatic_model_training)으로 "hey mono" 합성 음성
   데이터셋을 만들어 분류 모델을 학습한다 (Colab GPU).
2. 나온 hey_mono.onnx를 assets/wake/에 넣으면 WakeWordEngine이 우선 사용한다.
   (patch_android.py 다운로드 목록에 추가하거나 저장소에 직접 커밋)
