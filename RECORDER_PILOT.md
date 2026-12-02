# Office call recording auto-sync pilot (2026-12-02)

APS Connect does not record cellular call audio or control the Android Phone app's recorder. On a supported phone, staff first enables the phone's own automatic call recorder, then selects its readable recording folder once in **Phone / SIM setup → Office call recording files**. The **Auto-sync** switch controls uploading only. It starts OFF.

After a confirmed Office-SIM call event reaches CRM, the app queues that event. It scans only files directly inside the chosen folder and accepts a file only when its name contains the called number's last 10 digits and its modification time fits that call. If zero or multiple files fit, it leaves the event pending rather than guessing. It sends at most 12 MB per recording to the CRM office PC over the existing HTTPS gateway, using the staff login cookie. No audio goes to Supabase. The manager can play an office copy even when the staff phone is later offline.

The app has no durable background scheduler or boot receiver. Sync runs while APS Connect is running and catches up when the app opens again, for call events no more than 3 days old. Closing the app or losing the network can delay manager playback; it does not require a manual upload. A transfer already in flight may finish after the staff taps OFF.

Turning Auto-sync OFF clears unsent matches and prevents later uploads of them. It does not stop the Phone app recording locally. Deleting a phone file before upload makes it unavailable; deleting it after successful upload leaves the office copy. The manager's separate Delete action removes the office audio and retains deletion audit metadata.

## Acceptance gate before staff release

Draft call notice for owner review: “இந்த அழைப்பு சேவைத் தரத்திற்காக பதிவு செய்யப்படலாம் / This call may be recorded for service quality.” The owner must approve the actual wording and operating practice before any real calls are recorded. This draft is not an automatic announcement or legal approval.

Use a consenting test caller and Office SIM on each phone model. Record the Android version, Phone app, whether APS Connect is default Phone app, whether both voices are audible, whether Android's folder picker exposes the recorder folder, filename format, size, and modified time. Test both default-Phone choices. Then test one automatic upload, one offline retry, OFF, delete before sync, delete after sync, duplicate number leads, and playback on manager PC and phone. A phone whose built-in recorder has no readable folder or no number in the filename is unsupported by this pilot. Do not claim universal automatic recording from an emulator or a successful APK build.
