# Server health on the home screen

Add **NOVA · Server health** from the launcher's widget picker. Choose a saved server, or add the demo profile in NOVA first to try it with fictional readings. Choosing a server makes one check. The name, health and capacity are visible to anyone who can see your home screen. Give a profile a non-sensitive name.

- Tap **Refresh** for another check, even with NOVA closed and alerts off. The old figures disappear immediately. **Refresh queued** means Android is waiting to run the check. It can take longer when the device is offline or in Battery Saver. The widget never polls on a schedule and requires no notification permission.
- Tap the rest of the widget to open that server's **Array** tab in NOVA. The normal app lock applies.
- You can add several widgets. Each keeps its own selection even if you change the active server in NOVA. To change it, use the launcher's widget settings, or remove and add the widget again.
- The bar shows used space as a share of the total array capacity. The date and time are when NOVA received the reading. The timer starting with **+** shows elapsed time since then. These are snapshots. Refresh before acting on one.
- **Needs attention** uses the Overview checks available from array data and unread alerts and warnings. Problems such as disk errors take priority over a parity operation. For details, open NOVA. If the notifications query failed, the widget tells you that alerts are unavailable.
- When the app lock is enabled, the widget hides the name and figures and stops accepting refreshes. Disabling the lock requires a new reading. Editing a server also clears the reading. Deleting a profile never redirects its widget to another server.

## What a check uses

The widget reuses the read-only array and notification queries from [background checks](../README.md#alerts-outside-the-app). Real servers need an HTTPS address and permission to read the array and notifications. The local certificate must already be trusted or pinned. Redirects are refused. The demo reads a built-in sample without connecting to a server.

Android's widget host receives the displayed text, a capacity indicator and buttons. It receives no API key, request headers, certificate pins, URLs, notification contents or server error messages. The private app preferences hold the selected profile ID and the most recent summary, excluded from backup. Removing the widget removes its saved configuration.

## Quick acceptance check

1. Place a demo widget. Verify that it shows 33 of 48 TB, 68% used, a date and a running age. Tap the card to open the demo Array tab.
2. Place a second widget for a test profile. Check that selecting another profile inside NOVA leaves both widgets unchanged. Stop the test server, tap Refresh and verify that the failed reading replaces the previous capacity.
3. Enable the app lock. Both widgets should hide their names and readings. Disable the lock, refresh and remove one profile while its request is pending. The other profile must be unchanged and the late result must not restore the removed profile.
4. Try Russian and German, resize the widget and check the timestamp, status and refresh control.
5. With alerts off and a reachable HTTPS server selected, close NOVA, wait over a minute and tap Refresh. Check the reading time and repeat with Battery Saver on.
6. Tap Refresh while offline. The old capacity and timestamp should disappear immediately. Reconnect and verify that the pending check brings back fresh figures.
