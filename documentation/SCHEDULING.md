# Scheduling

The default `MANUAL` mode permits user-driven operations. `OFF` cancels upload work and allows listing and confirmed restoration while the feature is enabled. Choose `DAILY` or `WEEKLY` with a local time and a preferred weekday. Direct foreground calls run in the caller's coroutine. Use `enqueueSync()` for durable WorkManager execution.

WorkManager persists scheduled work through process death and reboot. Register the same instance and adapter in `Application.onCreate`. The automatic worker checks calendar windows and catches up once for the latest eligible missed window. Android can delay execution due to battery policy, network availability and other device conditions. Scheduled work does not apply restores. Explicitly confirmed restores can use a separate background operation when an authorized host opts in.

`CONNECTED`, `METERED`, and `UNMETERED` use corresponding WorkManager constraints. `WIFI` uses the connected constraint and checks the active Wi-Fi transport. In all modes, cloud transfers require Android-validated internet. Metering and transport are independent, so a metered Wi-Fi network qualifies for both the Wi-Fi-only and metered-only policies. The live transport rechecks while streaming. Retryable worker failures use bounded exponential backoff and a persisted Dropbox retry-after deadline where available. A periodic retry is bound to one schedule window. Expiry releases its reservation even if the device is still offline. Cancelling a waiting notification suppresses that request's retry in its current window and leaves the ordinary schedule in place. [Background operations](BACKGROUND-OPERATIONS.md)

Clock and timezone changes cause calendar scheduling to be reevaluated. A new Dropbox account sets a fresh worker generation. Disconnect and disablement invalidate active operations and cancel queued work. A namespaced periodic request targets each next calendar occurrence, with an hourly fallback. Edits during an automatic upload leave the window open for a follow-up. Actual execution times are inexact.

The default preferred time is 03:00 local and the default weekday is Sunday; the default network is CONNECTED. Retention deletion also rechecks the configured network policy. Listing and explicit restore review are read operations, not scheduled upload work.

Changing backup frequency, time, weekday or network updates the scheduled worker without starting a new upload. The scheduler awaits WorkManager's update before reporting success; an obsolete worker rechecks current settings before attempting a backup.
