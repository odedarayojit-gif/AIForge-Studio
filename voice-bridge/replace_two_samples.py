import time
from pathlib import Path

import numpy as np
import sounddevice as sd
import soundfile as sf

RATE = 44100
SECONDS = 5
SECURITY = Path.home() / ".aiforge" / "voice-security"


def record(path, label):
    print()
    print("=" * 60)
    print(label)
    print("=" * 60)
    print("Recording starts in 2 seconds...")
    time.sleep(2)

    audio = sd.rec(
        RATE * SECONDS,
        samplerate=RATE,
        channels=1,
        dtype="float32",
    )

    sd.wait()

    audio = np.asarray(
        audio[:, 0],
        dtype=np.float32,
    )

    audio = np.clip(
        audio,
        -1.0,
        1.0,
    )

    rms = float(
        np.sqrt(
            np.mean(audio * audio)
        )
    )

    peak = float(
        np.max(np.abs(audio))
    )

    print(f"RMS : {rms:.6f}")
    print(f"Peak: {peak:.6f}")

    if rms < 0.01:
        raise RuntimeError(
            "Recording is too quiet. Please record again."
        )

    sf.write(
        str(path),
        audio,
        RATE,
        subtype="PCM_16",
    )

    print(f"Saved: {path}")


def main():

    your_file = (
        SECURITY
        / "dataset"
        / "your_voice"
        / "your_01.wav"
    )

    other_file = (
        SECURITY
        / "dataset"
        / "other_voices"
        / "other_05.wav"
    )

    record(
        your_file,
        "YOUR VOICE — replacement for your_01.wav",
    )

    print()
    input(
        "Ab OTHER SPEAKER ready ho to ENTER dabao..."
    )

    record(
        other_file,
        "OTHER SPEAKER — replacement for other_05.wav",
    )

    print()
    print("✅ Both bad samples replaced.")


if __name__ == "__main__":
    main()
