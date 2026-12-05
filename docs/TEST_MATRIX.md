# Device validation

Run on POCO C75 with HyperOS 3 and on stock Android where available.

| Scenario | Expected behavior |
| --- | --- |
| Start a one-minute session in regular mode, use Home or Recents and reopen a nonexempt app | Focus view covers the app again until the timer ends. |
| Open Phone, Clock, Android Settings and the emergency screen | These stay accessible with a session in progress. |
| Start a strict session, turn the screen off and unlock | The screen locks again after successful unlock. Keyguard and emergency actions remain accessible. |
| Ring the phone without call rejection | Focus does not lock the screen while the phone rings or is in a call. |
| Enable call rejection, test with a saved and an unsaved visible number | Eligible calls are rejected during strict focus. Saved contacts are eligible only with contacts permission. |
| Enable message quieting and send an SMS | During strict focus, the message arrives with no message notification sound where the DND policy applies. Check that the alarm and nonrejected call still ring, and that alerts return at session end. |
| Restart the phone during a session, then complete first unlock | The app restores timing and the focus screen once Android has rebound the enabled service. |
| Turn off accessibility during a session | The overlay is removed and automated rejection stops. |
| Finish a scheduled or timed session | Overlay and automatic message quieting are removed without extending the session. |
| Change a protected setting outside the noon window while night protection is armed | The change is rejected. |
