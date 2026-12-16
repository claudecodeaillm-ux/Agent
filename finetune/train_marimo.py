# /// script
# requires-python = ">=3.10"
# dependencies = ["marimo"]
# ///
"""드피 에이전트 파인튜닝 노트북 (marimo) — Hugging Face Transformers + PEFT

사용법:
- 로컬:  marimo edit train_marimo.py
- Colab/Kaggle 무료 GPU: 이 파일과 dataset.jsonl을 업로드한 뒤 셀을 순서대로 실행.
  GPU가 없으면 학습이 매우 느리니 GPU 런타임을 켜세요.
"""

import marimo

__generated_with = "0.10.0"
app = marimo.App(width="medium")


@app.cell
def _():
    import marimo as mo

    mo.md(
        """
        # 🥒 드피 에이전트 파인튜닝 (HF Transformers + PEFT)

        똑똑한 오픈 모델(**Qwen3-8B**)에 LoRA로 드피 에이전트의
        말투·도구 호출 방식을 가르칩니다.

        - 데이터: `dataset.jsonl` (채팅 형식, 도구 호출 포함)
        - 학습: Transformers + PEFT + TRL, 4bit 양자화(QLoRA) — 무료 GPU T4 16GB 가능
        - 결과: LoRA 어댑터를 `depiy-lora/`에 저장, 허깅페이스 업로드 가능
        """
    )
    return (mo,)


@app.cell
def _(mo):
    # 1) GPU 확인
    try:
        import torch

        gpu = torch.cuda.get_device_name(0) if torch.cuda.is_available() else None
    except ImportError:
        gpu = None
    mo.md(f"**GPU:** {gpu or '없음 — Colab/Kaggle에서 GPU 런타임을 켜주세요'}")
    return (gpu,)


@app.cell
def _():
    # 2) 설치 (Colab/Kaggle에서 한 번만)
    # !pip install -q transformers peft trl accelerate bitsandbytes datasets
    BASE_MODEL = "Qwen/Qwen3-8B"
    MAX_SEQ = 2048
    return BASE_MODEL, MAX_SEQ


@app.cell
def _(BASE_MODEL):
    # 3) 모델 + 토크나이저 (4bit QLoRA)
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig

    bnb = BitsAndBytesConfig(
        load_in_4bit=True,
        bnb_4bit_quant_type="nf4",
        bnb_4bit_compute_dtype=torch.bfloat16,
        bnb_4bit_use_double_quant=True,
    )
    tokenizer = AutoTokenizer.from_pretrained(BASE_MODEL)
    if tokenizer.pad_token is None:
        tokenizer.pad_token = tokenizer.eos_token
    model = AutoModelForCausalLM.from_pretrained(
        BASE_MODEL,
        quantization_config=bnb,
        device_map="auto",
        torch_dtype=torch.bfloat16,
    )
    model.config.use_cache = False
    return model, tokenizer, torch


@app.cell
def _(model):
    # 4) LoRA 어댑터 붙이기 (PEFT)
    from peft import LoraConfig, get_peft_model, prepare_model_for_kbit_training

    model_prepped = prepare_model_for_kbit_training(model)
    lora = LoraConfig(
        r=16,
        lora_alpha=16,
        lora_dropout=0.05,
        bias="none",
        task_type="CAUSAL_LM",
        target_modules=[
            "q_proj", "k_proj", "v_proj", "o_proj",
            "gate_proj", "up_proj", "down_proj",
        ],
    )
    peft_model = get_peft_model(model_prepped, lora)
    peft_model.print_trainable_parameters()
    return (peft_model,)


@app.cell
def _(tokenizer):
    # 5) 데이터셋 — dataset.jsonl을 채팅 템플릿 텍스트로 변환
    from datasets import load_dataset

    ds = load_dataset("json", data_files="dataset.jsonl", split="train")

    def to_text(batch):
        return {
            "text": [
                tokenizer.apply_chat_template(
                    msgs, tokenize=False, add_generation_prompt=False
                )
                for msgs in batch["messages"]
            ]
        }

    ds = ds.map(to_text, batched=True, remove_columns=ds.column_names)
    print(ds)
    return (ds,)


@app.cell
def _(MAX_SEQ, ds, peft_model, tokenizer):
    # 6) 학습 (TRL SFTTrainer)
    from trl import SFTConfig, SFTTrainer

    trainer = SFTTrainer(
        model=peft_model,
        processing_class=tokenizer,
        train_dataset=ds,
        args=SFTConfig(
            per_device_train_batch_size=2,
            gradient_accumulation_steps=4,
            warmup_steps=5,
            num_train_epochs=3,
            learning_rate=2e-4,
            logging_steps=5,
            optim="paged_adamw_8bit",
            weight_decay=0.01,
            lr_scheduler_type="linear",
            seed=3407,
            output_dir="outputs",
            max_length=MAX_SEQ,
            dataset_text_field="text",
            report_to="none",
            gradient_checkpointing=True,
        ),
    )
    trainer.train()
    return (trainer,)


@app.cell
def _(peft_model, tokenizer):
    # 7) 저장 — LoRA 어댑터 (허깅페이스에 그대로 업로드 가능)
    peft_model.save_pretrained("depiy-lora")
    tokenizer.save_pretrained("depiy-lora")
    # 허깅페이스 허브에 올리려면:
    # peft_model.push_to_hub("사용자이름/depiy-agent-lora")
    print("저장 완료: depiy-lora/")
    return


@app.cell
def _(peft_model, tokenizer, torch):
    # 8) 테스트 추론
    peft_model.eval()
    msgs = [{"role": "user", "content": "서울 날씨 어때?"}]
    inputs = tokenizer.apply_chat_template(
        msgs, tokenize=True, add_generation_prompt=True, return_tensors="pt"
    ).to(peft_model.device)
    with torch.no_grad():
        out = peft_model.generate(
            input_ids=inputs, max_new_tokens=128, temperature=0.7, do_sample=True
        )
    print(tokenizer.decode(out[0][inputs.shape[1]:], skip_special_tokens=True))
    return


if __name__ == "__main__":
    app.run()
