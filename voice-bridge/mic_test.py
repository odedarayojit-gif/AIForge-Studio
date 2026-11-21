import queue
import time

import numpy as np
import sounddevice as sd


SAMPLE_RATE = 16000
CHANNELS = 1
BLOCKSIZE = 1024

audio_queue = queue.Queue(
    maxsize=50
)


def callback(
    indata,
    frames,
    time_info,
    status
):

    if status:

        print(
            "STATUS =",
            status
        )

    try:

        audio = np.copy(
            indata[:, 0]
        )

        audio_queue.put_nowait(
            audio
        )

    except queue.Full:

        pass


print(
    "===================================="
)

print(
    "MICROPHONE TEST"
)

print(
    "===================================="
)

print(
    "INPUT DEVICE =",
    sd.query_devices(
        kind="input"
    )
)

print(
    "DEFAULT DEVICE =",
    sd.default.device
)

print(
    "Speak for 10 seconds..."
)

started = time.time()

with sd.InputStream(
    samplerate=SAMPLE_RATE,
    channels=CHANNELS,
    dtype="float32",
    blocksize=BLOCKSIZE,
    latency="high",
    callback=callback
):

    while (
        time.time() - started
        < 10
    ):

        try:

            audio = audio_queue.get(
                timeout=1
            )

            rms = float(
                np.sqrt(
                    np.mean(
                        np.square(audio)
                    )
                )
            )

            print(
                "MIC ENERGY =",
                round(
                    rms,
                    5
                )
            )

        except queue.Empty:

            pass

print(
    "===================================="
)

print(
    "MIC TEST FINISHED"
)

print(
    "===================================="
)