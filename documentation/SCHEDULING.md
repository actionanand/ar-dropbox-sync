# Scheduling

The default `MANUAL` mode permits user-driven operations. `OFF` cancels upload work and allows listing and confirmed restoration while the feature is enabled. Choose `DAILY` or `WEEKLY` with a local time and a preferred weekday. Direct foreground calls run in the caller's coroutine. Use `enqueueSync()` for durable WorkManager execution.

WorkManager persists work through process death and reboot. Register the same instance and adapter in `Application.onCreate`. The automatic worker checks calendar windows and catches up once for the latest eligible missed window. Android can delay execution due to battery policy, network availability and other device conditions. The library never applies a restore in the background.

`CONNECTED` and `UNMETERED` are WorkManager constraints. `WIFI` requires the active network to advertise a Wi-Fi transport when background work starts. Android can switch networks after that check. Retryable background operations use exponential backoff and a persisted Dropbox retry-after deadline where available.

Clock and timezone changes cause calendar scheduling to be reevaluated. A new Dropbox account sets a fresh worker generation. Disconnect and disablement invalidate active operations and cancel queued work. A namespaced periodic request targets each next calendar occurrence, with an hourly fallback. Edits during an automatic upload leave the window open for a follow-up. Actual execution times are inexact.
