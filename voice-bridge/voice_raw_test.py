import time
from pathlib import Path

import numpy as np
import sounddevice as sd
import soundfile as sf
from resemblyzer import VoiceEncoder, preprocess_wav


MIC_SAMPLE_RATE = 44_100
RECORD_SECONDS = 7

SECURITY_DIR = (
    Path.home()
    / ".aiforge"
    / "voice-security"
)

PROFILE_FILE = (
    SECURITY_DIR
    / "voice_profile.npy"
)

OUTPUT_FILE = (
    SECURITY_DIR
    / "fresh_raw_test.wav"
)


def cosine_score(a, b):

    a = a.astype(np.float32)
    b = b.astype(np.float32)

    a_norm = np.linalg.norm(a)
    b_norm = np.linalg.norm(b)

    if a_norm == 0 or b_norm == 0:
        return 0.0

    return float(
        np.dot(
            a / a_norm,
            b / b_norm
        )
    )


def main():

    print()
    print("=" * 60)
    print(" AIForge Fresh Raw Microphone Test")
    print("=" * 60)

    if not PROFILE_FILE.exists():

        raise FileNotFoundError(
            f"Voice profile not found: {PROFILE_FILE}"
        )

    print()
    print("Using microphone:")
    print(
        sd.query_devices(
            sd.default.device[0]
        )["name"]
    )

    print()
    print(
        "Speak naturally for 7 seconds."
    )
    print(
        "Use the SAME microphone you use with AIForge."
    )
    print()

    time.sleep(2)

    audio = sd.rec(
        int(
            MIC_SAMPLE_RATE
            * RECORD_SECONDS
        ),
        samplerate=MIC_SAMPLE_RATE,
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
            np.mean(
                audio * audio
            )
        )
    )

    peak = float(
        np.max(
            np.abs(audio)
        )
    )

    print()
    print(
        f"RMS  : {rms:.6f}"
    )

    print(
        f"Peak : {peak:.6f}"
    )

    sf.write(
        str(OUTPUT_FILE),
        audio,
        MIC_SAMPLE_RATE,
        subtype="PCM_16",
    )

    print()
    print(
        f"Saved: {OUTPUT_FILE}"
    )

    encoder = VoiceEncoder()

    profile = np.load(
        PROFILE_FILE
    ).astype(
        np.float32
    )

    test_embedding = encoder.embed_utterance(
        preprocess_wav(
            str(OUTPUT_FILE)
        )
    )

    score = cosine_score(
        profile,
        test_embedding
    )

    print()
    print("=" * 60)
    print(
        f"FRESH RAW MIC SCORE: {score:.4f}"
    )
    print("=" * 60)

    print()
    print(
        "Now testing the same WAV again through preprocess_wav()."
    )

    second_embedding = encoder.embed_utterance(
        preprocess_wav(
            str(OUTPUT_FILE)
        )
    )

    second_score = cosine_score(
        profile,
        second_embedding
    )

    print(
        f"SECOND PASS SCORE   : {second_score:.4f}"
    )

    print()
    print("=" * 60)


if __name__ == "__main__":
    main()