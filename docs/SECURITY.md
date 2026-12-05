# Focus permissions and boundaries

- The accessibility service observes window-state events and uses only the package and class names. It does not retrieve the window tree. Protecting selected apps and showing the focus screen are local operations.
- The full-screen accessibility overlay covers app content while the service is connected. System navigation, Android settings, the keyguard, phone, messaging and alarm apps are exempt. When the user returns to a protected screen during the session, the overlay is shown again.
- Strict focus uses the Android accessibility lock-screen action. The service skips the action while keyguard is visible or a call is ringing or active. It can act after first unlock following a reboot.
- Call screening is opt-in. The platform decides which calls are eligible. Without the optional contacts permission, saved contacts retain access. The service allows calls that the network identifies as emergency calls.
- Optional message quieting uses an app-owned DND rule on Android 15 and later. It silences notification categories for messages and conversations while preserving calls and alarms in this rule. The SMS app receives and stores the message normally. Other DND rules and channel settings can affect final notification behavior.
- Focus sessions, preferences and the hashed recovery credential are persistent app data. The owner of the phone controls permissions and uninstall through Android settings. Force stop, OEM service shutdown and Safe Mode can interrupt protection.
