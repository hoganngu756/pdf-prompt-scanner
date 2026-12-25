# Command-line guide

The command-line tool runs the same checks as the web app on your own machine. AI analysis is off unless you pass `--ai`, so nothing is sent anywhere by default.

## Install

1. Install a Java 21 JDK, and Tesseract to read text in images.

   macOS, with [Homebrew](https://brew.sh):
   ```bash
   brew install --cask temurin@21
   brew install tesseract
   ```
   Debian or Ubuntu:
   ```bash
   sudo apt install openjdk-21-jdk tesseract-ocr
   ```
   Windows: use [WSL](https://learn.microsoft.com/windows/wsl/install) and follow the Ubuntu steps.

   `java -version` should then report 21 or later. Without Tesseract the tool still runs, but text inside images isn't read.

2. Download the code and build the tool. Maven comes with the repository:
   ```bash
   git clone https://github.com/hoganngu756/pdf-prompt-scanner.git
   cd pdf-prompt-scanner
   (cd backend && ./mvnw -pl cli -am package -DskipTests)
   ```

3. Optionally, put it on your PATH so `promptscanner` works from any folder:
   ```bash
   sudo ln -s "$PWD/bin/promptscanner" /usr/local/bin/promptscanner
   ```

To update, run `git pull` in the `pdf-prompt-scanner` folder and repeat the build command from step 2.

## Options

```bash
bin/promptscanner [options] <file.pdf>...
```

| Option | |
|---|---|
| `--ai` | Also run AI analysis (needs `GEMINI_API_KEY`; sends the text to Google) |
| `--json` | Print the results as JSON, one entry per file |
| `--no-rules` | Skip the heuristic rules |
| `--time-limit SECONDS` | Time allowed per file; default 300, `0` for none |

`promptscanner --help` lists everything.

## Exit codes

| Code | Meaning |
|---|---|
| `0` | Every file is clean |
| `1` | Injection detected |
| `2` | Inconclusive: part of a file couldn't be checked |
| `3` | A file couldn't be scanned |
| `64` | The command was used wrongly |

With several files, the code is for the worst result, from best to worst: `0`, `2`, `3`, `1`. To stop a script on anything but a clean result:

```bash
promptscanner uploads/*.pdf || exit 1
```
