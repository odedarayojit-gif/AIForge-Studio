import asyncio
import os

from google import genai
from google.genai import types


MODEL_NAME = "gemini-3.8-live"


async def main():

    api_key = os.getenv("GEMINI_API_KEY")

    if not api_key:
        print("GEMINI_API_KEY is missing.")
        return

    client = genai.Client(
        api_key=api_key
    )

    config = types.LiveConnectConfig(
        response_modalities=["AUDIO"],
        input_audio_transcription=types.AudioTranscriptionConfig(),
        output_audio_transcription=types.AudioTranscriptionConfig(),
    )

    print("Connecting...")

    async with client.aio.live.connect(
        model=MODEL_NAME,
        config=config,
    ) as session:

        print("CONNECTED")

        await session.send_client_content(
            turns=types.Content(
                role="user",
                parts=[
                    types.Part(
                        text="Hello bhai."
                    )
                ],
            ),
            turn_complete=True,
        )

        print("TEXT SENT")

        async for message in session.receive():

            print(
                "RECEIVED:",
                type(message).__name__
            )

            server_content = getattr(
                message,
                "server_content",
                None,
            )

            if server_content:

                if server_content.input_transcription:
                    print(
                        "USER:",
                        server_content.input_transcription.text
                    )

                if server_content.output_transcription:
                    print(
                        "AI:",
                        server_content.output_transcription.text
                    )

                if server_content.model_turn:

                    for part in server_content.model_turn.parts:

                        if part.inline_data:

                            print(
                                "AUDIO RECEIVED:",
                                len(part.inline_data.data),
                                "bytes"
                            )

            if (
                server_content
                and server_content.turn_complete
            ):

                print("TURN COMPLETE")
                break

    print("DONE")


if __name__ == "__main__":
    asyncio.run(main())