# Phone Whisperer: training the phone's brain

This folder makes the small AI model that runs on the phone and decides what to tap next.
You don't need a powerful computer: it runs for free on Google Colab.

## Run it in Colab (about 1 to 1.5 hours)

1. Go to https://colab.research.google.com and choose **File > Upload notebook**. Pick `PhoneWhisperer_Train.ipynb` from this folder.
2. Choose **Runtime > Change runtime type**, pick **T4 GPU**, and click Save.
3. Choose **Runtime > Run all**. When Google asks to connect your Drive, say yes.
4. If the notebook can't download the code from GitHub (for example the repo is private), it asks you to upload
   **train.zip**: zip this `train` folder on your computer and pick that file.
5. Wait. The notebook tests the model, trains it, tests it again and prints a before/after table.
6. At the end, **model.onnx** and **tokenizer.json** are saved to Google Drive in *PhoneWhisperer/model* and also downloaded.

## Put the model on the phone

1. On the phone, open the Google Drive app, go to *PhoneWhisperer > model*, and download **model.onnx** and **tokenizer.json**
   (three dots > Download). They go to the *Download* folder.
2. In Phone Whisperer, tap **Load model files** and pick the two files.
3. Always use the two files from the same run together.

## Teach it from your own phone (optional round 2)

Export your runs from the app (**phone_whisperer_runs.jsonl**), put the file in the *PhoneWhisperer* folder on Google Drive,
and run the notebook again. Step 9 trains on your good runs and learns to avoid the bad ones.

## What's in here

| File | What it does |
|---|---|
| `pw_format.py` | The exact prompt text the phone sends (mirrors `Prompt.java` byte for byte) |
| `uigen.py` | Makes random fake apps and tasks (cancel a subscription, hide old chats, change a setting...) |
| `bench.py` | The test: a perfect helper does the task in app A, then the model repeats it in app B from plain English |
| `gen_data.py` | Makes practice data from the fake apps |
| `train.py` | LoRA training (round 1), reward-weighted training and KTO on phone logs (round 2) |
| `export_onnx.py` | Makes the phone file: ONNX with KV cache, 4-bit weights |
| `onnx_runner.py` | Runs model.onnx the way the phone does |
| `fixtures/format_cases.json` | Prompt examples for checking the Java side |
| `tests/tiny_pipeline.py` | Runs everything on a computer without a GPU, using a tiny fake model |

Command line, if you prefer it: `python bench.py --model Qwen/Qwen2.5-0.5B-Instruct --episodes 200 --out results.json`
(also `--policy oracle`, `--policy random`, or `--onnx <folder>`).
