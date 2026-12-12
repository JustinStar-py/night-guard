# Device validation for 0.3.5-beta

Run on POCO C75 with HyperOS 3 and stock Android, including Android 16. These checks require devices.

| Scenario | Expected behavior |
| --- | --- |
| Upgrade with active timer, selected system apps, disabled strict setting | Remaining time survives. Daily night plan retains the setting. Selections migrate once into a disabled plan. |
| Upgrade during a temporary pause or with master off | No immediate scheduled lock. Opening the app explains migration. |
| Saturday 23:00–05:00 with 30 minute guard | At 22:30 stale edits fail. At 23:00 focus begins. Sunday 05:00 releases. |
| Two overlapping plans share one app | Overlay shows the end of the combined interval. Other apps remain usable under strict app-only focus. |
| Start timer with master off, change wall clock, reboot | No replacement or in-app cancellation. Verify elapsed time and recovery. |
| Change timezone or send system time change via system settings | Timezone alone causes no alert. TIME_SET recalculates alarms without ending active intervals early. |
| Unlock, use Home, Recents and Back gesture | Prompt relock on nonessential apps in strict phone focus. Internal settings, keyguard, dialer, SMS and alarms remain accessible. Back on focus does not change policy. |
| Receive call and end it | No screen lock while ringing or connected. Protection resumes afterwards. Check optional rejection with saved and unknown numbers. |
| Delete or disable the message rule, then reconcile during strict focus | Rule recreated. Messages arrive quietly. Calls and alarms remain allowed. Quieting ends after last strict plan. |
| Disconnect accessibility during focus | Real connection state shown and heartbeat warning when delivered. Check 15 minute active and 30 minute standby requests. |
| Deny exact alarms or notification permission | Readiness indicates missing access. Verify fallback alarm and visible boundary. |
| Light, dark, large fonts, TalkBack, reduced motion and hundreds of plans | Check readability, touch targets, launch time, list and app picker scrolling, and Persian, Arabic and Latin digit entry. |
