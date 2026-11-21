import time
import numpy as np
import sounddevice as sd


devices = sd.query_devices()

candidates = []

for index, device in enumerate(devices):

    if device["max_input_channels"] <= 0:
        continue

    name = device["name"]

    if "Stereo Mix" in name:
        continue

    if "PC Speaker" in name:
        continue

    candidates.append(
        (index, name)
    )


print()
print("=" * 70)
print(" AIForge MICROPHONE DEVICE TEST")
print("=" * 70)

print()
print("Available microphone candidates:")

for index, name in candidates:
    print(f"{index}: {name}")

print()
print("Testing each device.")
print("When recording starts, SPEAK normally for 2 seconds.")
print()

results = []

for index, name in candidates:

    print()
    print("-" * 70)
    print(f"DEVICE {index}: {name}")
    print("Speak now...")
    
    time.sleep(1)

    try:

        audio = sd.rec(
            88200,
            samplerate=44100,
            channels=1,
            dtype="float32",
            device=index,
        )

        sd.wait()

        audio = audio[:, 0]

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

        results.append(
            (
                index,
                name,
                rms,
                peak,
            )
        )

        print(
            f"RMS : {rms:.6f}"
        )

        print(
            f"PEAK: {peak:.6f}"
        )

    except Exception as exc:

        print(
            f"ERROR: {exc}"
        )


print()
print("=" * 70)
print(" RESULTS")
print("=" * 70)

for index, name, rms, peak in results:

    print(
        f"{index}: "
        f"RMS={rms:.6f} "
        f"PEAK={peak:.6f} "
        f"| {name}"
    )

print()
print("=" * 70)
