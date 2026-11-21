from pathlib import Path

import numpy as np
import soundfile as sf
import torch
from scipy.signal import resample_poly
from speechbrain.inference.speaker import SpeakerRecognition
SECURITY_DIR = (
    Path.home()
    / ".aiforge"
    / "voice-security"
)

MODEL_DIR = (
    SECURITY_DIR
    / "ecapa-model"
)

SAMPLES = [
    SECURITY_DIR / "sample_1.wav",
    SECURITY_DIR / "sample_2.wav",
    SECURITY_DIR / "sample_3.wav",
]

LIVE_FILE = (
    SECURITY_DIR
    / "fresh_raw_test.wav"
)


def load_audio_16k(
    path: Path,
) -> torch.Tensor:

    audio, sample_rate = sf.read(
        str(path),
        dtype="float32",
    )

    if audio.ndim > 1:
        audio = audio.mean(
            axis=1
        )

    audio = np.asarray(
        audio,
        dtype=np.float32,
    )

    if sample_rate != 16000:

        audio = resample_poly(
            audio,
            16000,
            sample_rate,
        ).astype(
            np.float32
        )

    audio = np.clip(
        audio,
        -1.0,
        1.0,
    )

    waveform = torch.from_numpy(
        audio
    ).unsqueeze(
        0
    )

    return waveform


def verify(
    verifier,
    file1: Path,
    file2: Path,
):

    waveform1 = load_audio_16k(
        file1
    )

    waveform2 = load_audio_16k(
        file2
    )

    score, prediction = (
        verifier.verify_batch(
            waveform1,
            waveform2,
        )
    )

    return (
        float(score.squeeze().item()),
        int(prediction.squeeze().item()),
    )


def main():

    print()
    print("=" * 60)
    print(" AIForge ECAPA Speaker Verification")
    print("=" * 60)

    for file in SAMPLES + [LIVE_FILE]:

        if not file.exists():

            raise FileNotFoundError(
                f"Missing audio file: {file}"
            )

    print()
    print("Loading ECAPA model...")

    verifier = SpeakerRecognition.from_hparams(
        source="speechbrain/spkrec-ecapa-voxceleb",
        
    )

    print("ECAPA model ready.")

    print()
    print("=" * 60)
    print("ENROLLMENT ↔ ENROLLMENT")
    print("=" * 60)

    for i in range(len(SAMPLES)):

        for j in range(i + 1, len(SAMPLES)):

            score, prediction = verify(
                verifier,
                SAMPLES[i],
                SAMPLES[j],
            )

            print(
                f"sample_{i + 1} ↔ sample_{j + 1}"
                f" | score={score:.4f}"
                f" | same={prediction}"
            )

    print()
    print("=" * 60)
    print("LIVE ↔ ENROLLMENT")
    print("=" * 60)

    live_scores = []

    for index, sample in enumerate(
        SAMPLES,
        start=1,
    ):

        score, prediction = verify(
            verifier,
            LIVE_FILE,
            sample,
        )

        live_scores.append(score)

        print(
            f"live ↔ sample_{index}"
            f" | score={score:.4f}"
            f" | same={prediction}"
        )

    print()
    print("=" * 60)
    print("RESULT")
    print("=" * 60)

    print(
        f"Best live score : {max(live_scores):.4f}"
    )

    print(
        f"Mean live score : "
        f"{sum(live_scores) / len(live_scores):.4f}"
    )

    print("=" * 60)


if __name__ == "__main__":
    main()