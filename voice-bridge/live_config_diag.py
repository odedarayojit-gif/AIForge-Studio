import asyncio
import os

from google import genai
from google.genai import types


MODEL_NAME = "gemini-3.8-live"


async def test_config(
    name: str,
    config: types.LiveConnectConfig,
):

    print()
    print("=" * 60)
    print(f"TEST: {name}")
    print("=" * 60)

    client = genai.Client(
        api_key=os.getenv("GEMINI_API_KEY")
    )

    try:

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
                            text="Hello"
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

                    if server_content.output_transcription:
                        print(
                            "AI:",
                            server_content
                            .output_transcription
                            .text
                        )

                    if server_content.turn_complete:
                        print(
                            "TURN COMPLETE"
                        )
                        break

            print("PASS")

    except Exception as exc:

        print(
            f"FAILED: {type(exc).__name__}: {exc}"
        )


async def main():

    # ------------------------------------------------------------
    # TEST 1: basic
    # ------------------------------------------------------------

    await test_config(
        "BASIC",
        types.LiveConnectConfig(
            response_modalities=["AUDIO"],
            input_audio_transcription=(
                types.AudioTranscriptionConfig()
            ),
            output_audio_transcription=(
                types.AudioTranscriptionConfig()
            ),
        ),
    )

    # ------------------------------------------------------------
    # TEST 2: realtime VAD
    # ------------------------------------------------------------

    await test_config(
        "REALTIME VAD",
        types.LiveConnectConfig(
            response_modalities=["AUDIO"],
            input_audio_transcription=(
                types.AudioTranscriptionConfig()
            ),
            output_audio_transcription=(
                types.AudioTranscriptionConfig()
            ),
            realtime_input_config=(
                types.RealtimeInputConfig(
                    automatic_activity_detection=(
                        types.AutomaticActivityDetection(
                            disabled=False,
                            start_of_speech_sensitivity=(
                                types.StartSensitivity
                                .START_SENSITIVITY_HIGH
                            ),
                            end_of_speech_sensitivity=(
                                types.EndSensitivity
                                .END_SENSITIVITY_LOW
                            ),
                            prefix_padding_ms=400,
                            silence_duration_ms=800,
                        )
                    )
                )
            ),
        ),
    )

    # ------------------------------------------------------------
    # TEST 3: tools
    # ------------------------------------------------------------

    await test_config(
        "TOOLS",
        types.LiveConnectConfig(
            response_modalities=["AUDIO"],
            tools=[
                types.Tool(
                    function_declarations=[
                        types.FunctionDeclaration(
                            name="test_tool",
                            description=(
                                "Test tool."
                            ),
                            parameters_json_schema={
                                "type": "object",
                                "properties": {},
                            },
                        )
                    ]
                )
            ],
        ),
    )

    # ------------------------------------------------------------
    # TEST 4: realtime VAD + tools
    # ------------------------------------------------------------

    await test_config(
        "REALTIME VAD + TOOLS",
        types.LiveConnectConfig(
            response_modalities=["AUDIO"],
            tools=[
                types.Tool(
                    function_declarations=[
                        types.FunctionDeclaration(
                            name="test_tool",
                            description=(
                                "Test tool."
                            ),
                            parameters_json_schema={
                                "type": "object",
                                "properties": {},
                            },
                        )
                    ]
                )
            ],
            realtime_input_config=(
                types.RealtimeInputConfig(
                    automatic_activity_detection=(
                        types.AutomaticActivityDetection(
                            disabled=False,
                            start_of_speech_sensitivity=(
                                types.StartSensitivity
                                .START_SENSITIVITY_HIGH
                            ),
                            end_of_speech_sensitivity=(
                                types.EndSensitivity
                                .END_SENSITIVITY_LOW
                            ),
                            prefix_padding_ms=400,
                            silence_duration_ms=800,
                        )
                    )
                )
            ),
        ),
    )


if __name__ == "__main__":
    asyncio.run(main())