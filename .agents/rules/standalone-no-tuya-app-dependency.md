# Mandatory 100% Standalone Rule: Zero Dependency on Tuya / Smart Life Apps

SmartDoorCam must remain 100% standalone so the user can uninstall and abandon the official Tuya / Smart Life mobile apps completely:

1. **No Tuya App Notification Bridge:** Never implement `NotificationListenerService` hooks, notification interceptors, or any integration that relies on `com.tuya.smart`, `com.tuya.smartlife`, or any external app being installed on the phone.
2. **Direct Standalone Operation Only:** All background triggers, screen-off wakeups, headless Native WebRTC bursts, on-device Face AI, local recordings, and notifications must run 100% independently via Tuya Cloud OpenAPI + native Android scheduling (`AlarmManager` `SCHEDULE_EXACT_ALARM`, `AlertMonitorService`, `WorkManager`).
