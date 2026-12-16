# febtt ai

말투 스타일에서 영감받은 AI 캐릭터 모델. 실존 인물 본인이 아닙니다.

- 베이스: Qwen/Qwen3-8B, 4bit QLoRA (fp16, T4 호환)
- 데이터: dataset-persona.jsonl (239개, 스타일 특징을 반영해 새로 창작한 대화 예시. 원본 메시지 복사 없음)
- 학습: [Colab 노트북](https://colab.research.google.com/github/claudecodeaillm-ux/Agent/blob/main/persona/train_persona.ipynb) — GPU(T4) 런타임에서 모두 실행
- 결과물: febtt-ai-lora.zip
