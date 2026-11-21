import time
from pathlib import Path

import numpy as np
import sounddevice as sd
from resemblyzer import VoiceEncoder, preprocess_wav
import soundfile as sf


SAMPLE_RATE = 16000
RECORD_SECONDS = 5

PROFILE_FILE = (
    Path.home()
    / ".aiforge"
    / "voice-security"
    / "voice_profile.npy"
)

TEST_FILE = (
    Path.home()
    / ".aiforge"
    / "voice-security"
    / "live_test.wav"
)


def main():

    if not PROFILE_FILE.exists():
        raise FileNotFoundError(
            f"Voice profile not found: {PROFILE_FILE}"
        )

    print()
    print("==========================================")
    print(" AIForge Live Voice Test")
    print("==========================================")
    print()
    print("5 seconds me normal voice me bolo:")
    print("Hello bhai, this is my normal AIForge voice.")
    print()

    time.sleep(2)

    audio = sd.rec(
        int(SAMPLE_RATE * RECORD_SECONDS),
        samplerate=SAMPLE_RATE,
        channels=1,
        dtype="float32",
    )

    sd.wait()

    audio = np.asarray(
        audio[:, 0],
        dtype=np.float32
    )

    sf.write(
        str(TEST_FILE),
        audio,
        SAMPLE_RATE
    )

    encoder = VoiceEncoder()

    profile = np.load(
        PROFILE_FILE
    ).astype(np.float32)

    wav = preprocess_wav(
        str(TEST_FILE)
    )

    embedding = encoder.embed_utterance(
        wav
    ).astype(np.float32)

    profile /= np.linalg.norm(profile)
    embedding /= np.linalg.norm(embedding)

    score = float(
        np.dot(
            profile,
            embedding
        )
    )

    TEMP_THRESHOLD = 0.86

    if score >= TEMP_THRESHOLD:
      result = "VOICE ACCEPTED"
    else:
      result = "VOICE REJECTED"
 
    print()
    print("==========================================")
    print(f"Live voice similarity: {score:.4f}")
    print("==========================================")
    print(f"Result: {result}")


if __name__ == "__main__":
    main()