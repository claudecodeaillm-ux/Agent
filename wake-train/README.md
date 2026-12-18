# hey mono 웨이크워드 모델 학습

openWakeWord 파이프라인(melspectrogram -> embedding) 위에 "hey mono" 전용
분류기를 학습한다. 분류기 입출력은 사전학습 모델과 동일: `[1,16,96] -> [1,1]`.

## 방법
- 긍정 샘플: piper-tts 합성 음성 "hey mono" (libritts_r 904화자 + arctic 18화자
  + 단일 화자 4종, 속도/노이즈 변형)
- 부정 샘플: 헷갈리는 구절(hey momo, hey mona, hey google 등), 일반 문장,
  노이즈/침묵
- 증강: 속도 섭동, 게인, 노이즈 믹스(SNR 3-25dB), 에코
- 분류기: Flatten -> LayerNorm -> 128 -> 64 -> 1 (numpy MLP, Adam)
- 검증: libritts 화자 분리(holdout) + 별도 구절 스트리밍 테스트

## 실행
```bash
python3 -m venv .venv
.venv/bin/pip install onnxruntime numpy piper-tts soundfile onnx
# voices/ 에 piper 음성, models/ 에 openWakeWord v0.5.1 모델 필요
.venv/bin/python gen_data.py   # 데이터 생성 (CPU, 수십 분)
.venv/bin/python train.py      # 학습 + hey_mono.onnx 내보내기
```

## 배포
`hey_mono.onnx`를 base64로 인코딩해 `native/wake/hey_mono.onnx.b64`에 넣으면
빌드 시 `scripts/patch_android.py`가 디코딩해 assets/wake에 넣고,
WakeWordEngine이 hey_jarvis보다 우선 사용한다.

## 한계
- 합성 음성만으로 학습해서 실제 사람 목소리, 특히 한국어 발음("헤이 모노")에서는
  성능이 떨어질 수 있다. 실사용 녹음으로 파인튜닝하면 좋아진다.
- piper 음성 라이선스: libritts_r 등은 CC BY 4.0 계열, openWakeWord 사전학습
  모델(mel/embedding)은 CC BY-NC-SA 4.0 (비상업).
