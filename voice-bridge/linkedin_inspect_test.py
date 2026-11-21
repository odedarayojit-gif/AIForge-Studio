import asyncio

from playwright_browser import (
    open_website,
    close_browser,
)

from communication_control import (
    inspect_conversation,
    read_visible_messages,
)


async def main():

    try:

        print("\n========== LINKEDIN OPEN ==========")

        opened = await open_website(
            "https://www.linkedin.com/messaging/"
        )

        print("Status:", opened.get("status"))
        print("Title:", opened.get("data", {}).get("title"))

        if not opened.get("ok"):
            print(opened)
            return

        print("\nBrowser open hai.")
        print("LinkedIn par manually login karo.")
        print("MFA/CAPTCHA aaye toh khud complete karo.")
        print("Ek existing conversation open karo.")

        input(
            "\nLogin aur conversation open hone ke baad "
            "PowerShell mein ENTER dabao: "
        )

        print("\n========== CONVERSATION INSPECTION ==========")

        inspected = await inspect_conversation()

        data = inspected.get("data", {})

        print("Status:", inspected.get("status"))
        print("Platform:", data.get("platform"))
        print("Title:", data.get("title"))
        print("CAPTCHA:", data.get("captcha_detected"))
        print("URL:", data.get("url"))
        print("Heading count:", len(data.get("headings", [])))
        print("Composer status:", data.get("composer_status"))
        print("Buttons detected:", len(data.get("buttons", [])))

        print("\n========== VISIBLE PAGE READ ==========")

        read = await read_visible_messages()

        print("Read status:", read.get("status"))
        print("Platform:", read.get("data", {}).get("platform"))
        print(
            "Visible characters:",
            len(read.get("data", {}).get("visible_text", ""))
        )

        print("\nLINKEDIN INSPECTION FINISHED.")

    finally:

        await close_browser()

        print("Browser closed. Persistent profile preserved.")


asyncio.run(main())
