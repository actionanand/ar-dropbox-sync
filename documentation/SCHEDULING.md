# Scheduling

The default `MANUAL` mode permits user-driven operations. `OFF` cancels upload work and allows listing and confirmed restoration while the feature is enabled. Choose `DAILY` or `WEEKLY` with a local time and a preferred weekday. Direct foreground calls run in the caller's coroutine. Use `enqueueSync()` for durable WorkManager execution.

WorkManager persists work through process death and reboot. Register the same instance and adapter in `Application.onCreate`. The automatic worker checks calendar windows and catches up once for the latest eligible missed window. Android can delay execution due to battery policy, network availability and other device conditions. The library never applies a restore in the background.

`CONNECTED` and `UNMETERED` are WorkManager constraints. `WIFI` also checks the active Wi-Fi transport. These policies apply to direct sync, manual backup and password rotation uploads. The live transport rechecks while streaming an upload. Android can still switch networks between checks. Retryable background operations use exponential backoff and a persisted Dropbox retry-after deadline where available.

Clock and timezone changes cause calendar scheduling to be reevaluated. A new Dropbox account sets a fresh worker generation. Disconnect and disablement invalidate active operations and cancel queued work. A namespaced periodic request targets each next calendar occurrence, with an hourly fallback. Edits during an automatic upload leave the window open for a follow-up. Actual execution times are inexact.

The default preferred time is 03:00 local and the default weekday is Sunday; the default network is CONNECTED. Retention deletion also rechecks the configured network policy. Listing and explicit restore review are read operations, not scheduled upload work.

Changing backup frequency, time, weekday or network updates the scheduled worker without starting a new upload. The scheduler awaits WorkManager's update before reporting success; an obsolete worker rechecks current settings before attempting a backup.
