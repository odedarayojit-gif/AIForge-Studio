from pathlib import Path
import json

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

DATASET_DIR = (
    SECURITY_DIR
    / "dataset"
)

YOUR_DIR = (
    DATASET_DIR
    / "your_voice"
)

OTHER_DIR = (
    DATASET_DIR
    / "other_voices"
)

OWNER_EMBEDDINGS_FILE = (
    SECURITY_DIR
    / "owner_ecapa_embeddings.npy"
)

CONFIG_FILE = (
    SECURITY_DIR
    / "ecapa_voice_security_config.json"
)

SAMPLE_RATE = 16000

TOP_K = 5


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

    if sample_rate != SAMPLE_RATE:

        audio = resample_poly(
            audio,
            SAMPLE_RATE,
            sample_rate,
        ).astype(
            np.float32
        )

    audio = np.clip(
        audio,
        -1.0,
        1.0,
    )

    return torch.from_numpy(
        audio
    ).unsqueeze(0)


def get_embedding(
    verifier,
    path: Path,
) -> np.ndarray:

    waveform = load_audio_16k(
        path
    )

    with torch.no_grad():

        embedding = verifier.encode_batch(
            waveform,
            normalize=True,
        )

    embedding = (
        embedding
        .detach()
        .cpu()
        .numpy()
        .reshape(-1)
        .astype(np.float32)
    )

    norm = np.linalg.norm(
        embedding
    )

    if norm == 0:

        raise RuntimeError(
            f"Invalid embedding: {path}"
        )

    return embedding / norm


def cosine_scores(
    embedding: np.ndarray,
    owner_embeddings: np.ndarray,
) -> np.ndarray:

    embedding = embedding.astype(
        np.float32
    )

    owner_embeddings = (
        owner_embeddings.astype(
            np.float32
        )
    )

    embedding /= np.linalg.norm(
        embedding
    )

    owner_norms = np.linalg.norm(
        owner_embeddings,
        axis=1,
        keepdims=True,
    )

    owner_embeddings = (
        owner_embeddings
        / owner_norms
    )

    return owner_embeddings @ embedding


def top_k_mean(
    scores: np.ndarray,
) -> float:

    if len(scores) == 0:

        return 0.0

    ordered = np.sort(
        scores
    )[::-1]

    selected = ordered[
        :min(
            TOP_K,
            len(ordered),
        )
    ]

    return float(
        np.mean(
            selected
        )
    )


def build_embeddings(
    verifier,
    files,
    label,
):

    embeddings = []

    total = len(files)

    for index, path in enumerate(
        files,
        start=1,
    ):

        print(
            f"{label} "
            f"{index}/{total}: "
            f"{path.name}"
        )

        embeddings.append(
            get_embedding(
                verifier,
                path,
            )
        )

    return np.stack(
        embeddings
    )


def genuine_leave_one_out_scores(
    genuine_embeddings,
):

    scores = []

    count = len(
        genuine_embeddings
    )

    for index in range(count):

        mask = np.ones(
            count,
            dtype=bool,
        )

        mask[index] = False

        owner_bank = (
            genuine_embeddings[
                mask
            ]
        )

        candidate_scores = cosine_scores(
            genuine_embeddings[index],
            owner_bank,
        )

        scores.append(
            top_k_mean(
                candidate_scores
            )
        )

    return np.array(
        scores,
        dtype=np.float32,
    )


def impostor_scores(
    impostor_embeddings,
    genuine_embeddings,
):

    scores = []

    for embedding in impostor_embeddings:

        candidate_scores = cosine_scores(
            embedding,
            genuine_embeddings,
        )

        scores.append(
            top_k_mean(
                candidate_scores
            )
        )

    return np.array(
        scores,
        dtype=np.float32,
    )


def find_threshold_metrics(
    threshold,
    genuine_scores,
    impostor_scores,
):

    false_rejects = int(
        np.sum(
            genuine_scores < threshold
        )
    )

    false_accepts = int(
        np.sum(
            impostor_scores >= threshold
        )
    )

    genuine_count = len(
        genuine_scores
    )

    impostor_count = len(
        impostor_scores
    )

    frr = (
        false_rejects
        / genuine_count
        if genuine_count
        else 0.0
    )

    far = (
        false_accepts
        / impostor_count
        if impostor_count
        else 0.0
    )

    return {
        "threshold": float(
            threshold
        ),
        "falseRejects": false_rejects,
        "falseAccepts": false_accepts,
        "falseRejectRate": float(frr),
        "falseAcceptRate": float(far),
    }


def generate_threshold_report(
    genuine_scores,
    impostor_scores,
):

    all_scores = np.concatenate(
        [
            genuine_scores,
            impostor_scores,
        ]
    )

    unique_scores = np.unique(
        all_scores
    )

    candidates = []

    if len(unique_scores) >= 2:

        midpoints = (
            unique_scores[:-1]
            + np.diff(
                unique_scores
            ) / 2.0
        )

        candidates.extend(
            midpoints.tolist()
        )

    candidates.extend(
        [
            float(
                np.min(
                    genuine_scores
                )
            ),
            float(
                np.max(
                    impostor_scores
                )
            ),
        ]
    )

    report = []

    for threshold in sorted(
        set(candidates)
    ):

        report.append(
            find_threshold_metrics(
                threshold,
                genuine_scores,
                impostor_scores,
            )
        )

    return report


def main():

    genuine_files = sorted(
        YOUR_DIR.glob(
            "your_*.wav"
        )
    )

    impostor_files = sorted(
        OTHER_DIR.glob(
            "other_*.wav"
        )
    )

    if len(genuine_files) != 20:

        raise RuntimeError(
            "Expected exactly 20 genuine "
            f"samples, found {len(genuine_files)}"
        )

    if len(impostor_files) != 20:

        raise RuntimeError(
            "Expected exactly 20 impostor "
            f"samples, found {len(impostor_files)}"
        )

    print()
    print("=" * 70)
    print(
        " AIForge ECAPA 20+20 CALIBRATION"
    )
    print("=" * 70)

    print()
    print(
        "Loading ECAPA model..."
    )

    verifier = (
        SpeakerRecognition.from_hparams(
            source=(
                "speechbrain/"
                "spkrec-ecapa-voxceleb"
            ),
        )
    )

    print(
        "ECAPA model ready."
    )

    # ============================================================
    # Owner voice bank
    # ============================================================

    print()
    print(
        "Building 20-sample owner voice bank..."
    )

    genuine_embeddings = build_embeddings(
        verifier,
        genuine_files,
        "Genuine",
    )

    # ============================================================
    # Other speakers
    # ============================================================

    print()
    print(
        "Building 20-sample impostor bank..."
    )

    impostor_embeddings = build_embeddings(
        verifier,
        impostor_files,
        "Impostor",
    )

    np.save(
        OWNER_EMBEDDINGS_FILE,
        genuine_embeddings,
    )

    # ============================================================
    # Scores
    # ============================================================

    print()
    print(
        "Calculating genuine leave-one-out scores..."
    )

    genuine_scores = (
        genuine_leave_one_out_scores(
            genuine_embeddings
        )
    )

    print(
        "Calculating impostor scores..."
    )

    impostor_score_values = (
        impostor_scores(
            impostor_embeddings,
            genuine_embeddings,
        )
    )

    # ============================================================
    # Print scores
    # ============================================================

    print()
    print("=" * 70)
    print(
        "GENUINE SCORES"
    )
    print("=" * 70)

    for index, score in enumerate(
        genuine_scores,
        start=1,
    ):

        print(
            f"genuine_{index:02d}: "
            f"{score:.4f}"
        )

    print()
    print(
        f"Genuine min : "
        f"{np.min(genuine_scores):.4f}"
    )

    print(
        f"Genuine max : "
        f"{np.max(genuine_scores):.4f}"
    )

    print(
        f"Genuine avg : "
        f"{np.mean(genuine_scores):.4f}"
    )

    print()
    print("=" * 70)
    print(
        "IMPOSTOR SCORES"
    )
    print("=" * 70)

    for index, score in enumerate(
        impostor_score_values,
        start=1,
    ):

        print(
            f"impostor_{index:02d}: "
            f"{score:.4f}"
        )

    print()
    print(
        f"Impostor min : "
        f"{np.min(impostor_score_values):.4f}"
    )

    print(
        f"Impostor max : "
        f"{np.max(impostor_score_values):.4f}"
    )

    print(
        f"Impostor avg : "
        f"{np.mean(impostor_score_values):.4f}"
    )

    # ============================================================
    # Threshold analysis
    # ============================================================

    threshold_report = (
        generate_threshold_report(
            genuine_scores,
            impostor_score_values,
        )
    )

    zero_false_accept = [
        item
        for item in threshold_report
        if item["falseAccepts"] == 0
    ]

    print()
    print("=" * 70)
    print(
        "THRESHOLD ANALYSIS"
    )
    print("=" * 70)

    if zero_false_accept:

        # Among thresholds with zero false accepts,
        # choose the one with the fewest false rejects.
        zero_false_accept.sort(
            key=lambda item: (
                item["falseRejects"],
                -item["threshold"],
            )
        )

        candidate = (
            zero_false_accept[0]
        )

        print()
        print(
            "Zero-false-accept threshold exists "
            "on this calibration dataset."
        )

        print(
            f"Candidate threshold: "
            f"{candidate['threshold']:.4f}"
        )

        print(
            f"False accepts: "
            f"{candidate['falseAccepts']}"
        )

        print(
            f"False rejects: "
            f"{candidate['falseRejects']}"
        )

    else:

        # Find threshold with lowest false accepts first.
        threshold_report.sort(
            key=lambda item: (
                item["falseAccepts"],
                item["falseRejects"],
                -item["threshold"],
            )
        )

        candidate = (
            threshold_report[0]
        )

        print()
        print(
            "⚠️ Genuine and impostor scores overlap."
        )

        print(
            "No threshold gives zero false accepts "
            "on this calibration dataset."
        )

        print(
            f"Lowest-FAR candidate: "
            f"{candidate['threshold']:.4f}"
        )

        print(
            f"False accepts: "
            f"{candidate['falseAccepts']}"
        )

        print(
            f"False rejects: "
            f"{candidate['falseRejects']}"
        )

    # ============================================================
    # Save configuration
    # ============================================================

    config = {

        "model": (
            "speechbrain/"
            "spkrec-ecapa-voxceleb"
        ),

        "sampleRate": SAMPLE_RATE,

        "topK": TOP_K,

        "ownerEmbeddingCount": 20,

        "thresholdCandidate": candidate[
            "threshold"
        ],

        "genuine": {
            "min": float(
                np.min(
                    genuine_scores
                )
            ),
            "max": float(
                np.max(
                    genuine_scores
                )
            ),
            "average": float(
                np.mean(
                    genuine_scores
                )
            ),
        },

        "impostor": {
            "min": float(
                np.min(
                    impostor_score_values
                )
            ),
            "max": float(
                np.max(
                    impostor_score_values
                )
            ),
            "average": float(
                np.mean(
                    impostor_score_values
                )
            ),
        },

        "calibration": candidate,

        "note": (
            "Threshold is calibrated only against "
            "the collected dataset. Additional "
            "unseen-speaker testing is recommended "
            "before relying on it for security."
        ),
    }

    with open(
        CONFIG_FILE,
        "w",
        encoding="utf-8",
    ) as file:

        json.dump(
            config,
            file,
            indent=2,
        )

    print()
    print("=" * 70)
    print(
        "FILES CREATED"
    )
    print("=" * 70)

    print(
        f"Owner embeddings:"
    )

    print(
        OWNER_EMBEDDINGS_FILE
    )

    print()
    print(
        f"Security config:"
    )

    print(
        CONFIG_FILE
    )

    print("=" * 70)


if __name__ == "__main__":
    main()