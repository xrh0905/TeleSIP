# TeleSIP Video Call Plan

Date: 2026-12-17
Status: Draft for implementation

## 1. Purpose

This plan describes the work for video calls in TeleSIP.
It obeys ASD-STE100 rules.
The plan covers call setup, InCallUI integration, video downgrade, and test work.

## 2. Scope

### 2.1 In scope

- The app can start an outgoing video call.
- The app can answer an incoming video call with two-way video.
- The app can answer an incoming video call with receive-only video.
- The app can answer an incoming video call as audio-only.
- The app can downgrade an active video call to audio-only.
- A remote endpoint can downgrade an active video call to audio-only.
- The app integrates with InCallUI through Android Telecom and `VideoProvider`.
- The app supports H.264 and VP8 video codecs.
- The account setting "Video calling" is off by default.
- The app rejects every upgrade from audio-only to video.

### 2.2 Out of scope

- An upgrade from an audio-only call to a video call.
- A local upgrade request from InCallUI.
- A remote request for video after a downgrade.
- A remote request for video on an audio-only call.
- Video add or remove on an active call in the native engine.
- Paused video in the first release. See Section 9.

### 2.3 Terms

- Upgrade: A change from audio-only to video on an active call.
- Downgrade: A change from video to audio-only on an active call.
- Video call: A call that is set up with audio and video.
- Two-way video: The app sends local video and shows remote video.
- Receive-only video: The app shows remote video and sends no local video.
- Audio-only call: A call that is set up with audio only.

## 3. Decisions

- The app selects the media mode at call setup.
- The engine does not add a video stream to an active call.
- The engine does not enable video after a downgrade.
- The app rejects all upgrade requests.
- The engine keeps the video stream inactive after a downgrade.
- The app stops camera capture and video display after a downgrade.
- The account switch controls Telecom capabilities and SIP video.
- The account switch is off for new accounts.
- The account switch is off for old accounts without this field.
- H.264 is the first video codec. VP8 is the second video codec.
- The build uses baresip `avcodec`, baresip `vp8`, FFmpeg, libx264, and libvpx.
- The build can include GPL components.
- The app uses Camera2 for local video and EGL for display surfaces.
- A remote video re-INVITE on an audio-only call gets an audio-only SDP answer.
- A missing camera permission does not stop video display. The app answers as receive-only video.

## 4. Change Set

### 4.1 Account and switch

- Add `Account.video` with default value `false`.
- Add the field to `values()`, `from()`, and `validate()`.
- Old account records must read `video=false` when the field is missing.
- Add a "Video calling" switch to `AccountEditor`.
- Pass the switch value to the engine configuration.
- When the switch is off, clear the account video codec list.
- When the switch is off, the engine must not use video.
- When the switch is off, the app hides the video call action.
- Add strings to `values` and `values-zh`.

### 4.2 Telecom

- Add `CAPABILITY_VIDEO_CALLING` and `CAPABILITY_SUPPORTS_VIDEO_CALLING` to the `PhoneAccount` when the switch is on.
- Make `PhoneLine.ensureRegistered()` compare the capability value.
- Make `PhoneLine.removeObsoleteLines()` accept the old and new capability values.
- Add `EXTRA_START_CALL_WITH_VIDEO_STATE` to `PhoneLine.place()` for outgoing video calls.
- Add `EXTRA_INCOMING_VIDEO_STATE` to `PhoneLine.incoming()` for incoming video calls.
- Pass `ConnectionRequest.videoState` through `SipConnectionService` to `CallManager`.
- Add `CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL` and `CAPABILITY_SUPPORTS_VT_REMOTE_BIDIRECTIONAL` to `SipConnection`.
- Keep the video capabilities when `SipConnection.connected()` runs.
- Add a `VideoProvider` implementation to `SipConnection`.
- Attach the `VideoProvider` before the connection changes to ringing or active state.
- Forward the `videoState` parameter in `onAnswer(videoState)`.
- Accept a downgrade request from InCallUI.
- Reject an upgrade request from InCallUI with `SESSION_MODIFY_REQUEST_FAIL`.
- Reject a paused request when the pause feature is off.
- Call `receiveSessionModifyRequest(AUDIO_ONLY)` after a remote downgrade.
- Call `setVideoState(AUDIO_ONLY)` after a downgrade.
- Remove the `VideoProvider` before `SipConnection.destroy()`.

### 4.3 Engine API

- Extend `SipCommand.Dial` with a video flag.
- Extend `SipCommand.Answer` with a video state value.
- Add a `SipCommand` for a local video downgrade.
- Add `Signal` values for video setup state, local downgrade result, and remote downgrade.
- Do not add a `Signal` value for upgrade.
- Use numeric values in events. Do not send SDP text or URIs.
- Keep command names shorter than 24 bytes.

### 4.4 Native engine

- Load `avcodec`, `vp8`, the Android display module, and the Android camera module in `engine.c`.
- Set `account_set_video_codecs(account, "H264,VP8")` when the switch is on.
- Clear the video codec list when the switch is off.
- Validate the video codec list before `ua_update_account()`.
- Set video size to 640x360, frame rate to 15, and bitrate to 600000.
- Set `avcodec_h264enc` to `libx264`.
- Set `avcodec_h264dec` to `h264`.
- Set `avcodec_profile_level_id` to `42e01f`.
- Enable the VP8 module with libvpx.
- Add a display module for EGL rendering to the Telecom Surface.
- Add a source module for Camera2 capture and preview.
- Use `ANativeWindow_setBuffersGeometry()` to set the preview size.
- Use `VIDMODE_ON` for outgoing video calls and `VIDMODE_OFF` for outgoing audio-only calls.
- Use `VIDMODE_ON` for an incoming video answer and `VIDMODE_OFF` for an audio-only answer.
- Use SDP `recvonly` for a receive-only video answer.
- Report the video offer in the incoming event.
- Report the negotiated video state after SDP negotiation.
- Report a remote downgrade to the app.
- Add a native downgrade command. Use a watched `call_modify()` request with a timeout.
- Copy the watched modify pattern from `call_request_hold()`.
- Roll back the video direction when the downgrade fails.
- Keep video inactive after a downgrade.
- Reject a remote video re-INVITE when the call is audio-only. Send an audio-only SDP answer.
- Stop video source and video display on hold, focus loss, downgrade, and call end.
- Stop video transmit when the call has no focus.
- Make media recovery rebuild the audio stream and the video stream.
- Request a keyframe after video display restarts.
- Close surfaces and video resources in `clear_call()`.

### 4.5 Baresip patches

- Add a watched video direction change API. Base it on `call_request_hold()`.
- Make the video downgrade use SDP `inactive`.
- Make the answer path reject a video offer when the call has no video stream.
- Make the answer path keep video inactive after a downgrade.
- Extend `call_recover_audio()` and `stream_rebind_audio()` to audio and video streams.
- Extend NAT regather to audio and video streams.
- Stop video transmit during hold and focus loss. Do not use the `sendonly` hold result for video transmit.
- Verify SRTP and DTLS-SRTP on the video stream.
- Verify H.264 `profile-level-id` and VP8 SDP negotiation with the test peer.

### 4.6 Build and licenses

- Add FFmpeg, libx264, and libvpx archives to `native/sources.json`.
- Add cross-compile steps to `native/build.ps1` for x86_64 and arm64-v8a.
- Add `avcodec` and `vp8` to the module list in `native/build.ps1`.
- Add the new static libraries to `Test-Link`.
- Add FFmpeg, libx264, and libvpx to `engine-baresip/src/main/cpp/CMakeLists.txt`.
- Build only the FFmpeg components that the engine uses.
- Add the license files to `native/assets/licenses/`.
- Update `docs/依赖许可.md`.
- Make sure `native/verify-apk.ps1` finds all license files.
- Keep the 16 KiB ELF alignment check.

### 4.7 App and UI

- Add `CallManager.place(target, video)`.
- Add `PhoneController.dial(input, video)`.
- Add a video flag to `Request.Dial`.
- Add a video call button to the dialer.
- Add `Access.CAMERA` and camera permission text.
- Require camera permission for an outgoing video call.
- Answer as receive-only video when camera permission is missing.
- Add camera and microphone service types to `MediaService`.
- Add `CAMERA` and `FOREGROUND_SERVICE_CAMERA` to `AndroidManifest.xml`.
- Add an optional camera feature with `required=false` to `AndroidManifest.xml`.
- Add video state handling to `CallSession` and `ManagedCall`.
- Handle setup video state, local downgrade, remote downgrade, and reject upgrade.
- Stop video when the call ends, when the engine stops, and when media permission fails.
- Keep the camera off during hold and focus loss.
- Show the video state in the call notification.
- Update `DialerTest` for the video call button and permission flow.

### 4.8 Tests and documents

- Add unit tests for video setup state, downgrade, rejected upgrade, and cleanup.
- Add device tests for PhoneAccount capability migration and default-off behavior.
- Add device tests for outgoing and incoming video extras.
- Add device tests for VideoProvider callbacks and surfaces.
- Add SIP tests for H.264 and VP8 offers and answers.
- Add SIP tests for local downgrade and remote downgrade.
- Add SIP tests for rejected local upgrade and rejected remote upgrade.
- Add SIP tests for audio-only calls with video offers.
- Add SIP tests for hold, focus loss, network change, and SRTP.
- Update `tests/README.md`, `docs/实现说明.md`, and `docs/使用指南.md`.

## 5. Work Plan

### Phase 0: Settings and checks

1. Confirm the scope in Section 2.
2. Test PhoneAccount capability changes on Android 16 and Android 17.
3. Extend TelecomProbe for Paused tests only if Phase 5 starts.

### Phase 1: Native media build

1. Add FFmpeg, libx264, and libvpx to the native build.
2. Add `avcodec` and `vp8` to baresip.
3. Build the Android display module with EGL.
4. Build the Android camera module with Camera2.
5. Make the display module render a test frame to a Telecom Surface.
6. Make the engine send and decode a local H.264 test stream.
7. Make the engine send and decode a local VP8 test stream.

### Phase 2: Native call control

1. Add video setup commands for outgoing calls.
2. Add video answer commands for incoming calls.
3. Add incoming video offer detection.
4. Add SDP negotiation events.
5. Add the local downgrade command with timeout and rollback.
6. Add remote downgrade detection.
7. Deny every remote video request after a downgrade.
8. Add video stop rules for hold and focus loss.
9. Extend media recovery to the video stream.
10. Verify SRTP and DTLS-SRTP for the video stream.

### Phase 3: Telecom and app

1. Add the VideoProvider and the video capabilities.
2. Add the video extras for incoming and outgoing calls.
3. Add setup video state to CallSession and CallManager.
4. Add local downgrade and remote downgrade flows.
5. Reject local upgrade and remote upgrade requests.
6. Add the account switch with default value false.
7. Add the camera permission and the media service types.
8. Add the dialer video call action.
9. Add the capability migration and old-line cleanup changes.
10. Add notification and strings.

### Phase 4: Tests and release

1. Run unit tests, lint, and native checks.
2. Run SIP tests for H.264 and VP8.
3. Run device tests on Android 16 and Android 17.
4. Test the switch-off line against video offers.
5. Test the video surface on a physical device.
6. Update documents and license files.
7. Run `package.ps1` and `verify-apk.ps1`.

### Phase 5: Paused video (optional)

1. Extend TelecomProbe with `CAPABILITY_CAN_PAUSE_VIDEO`.
2. Verify the InCallUI pause request and pause image behavior.
3. Add the local pause state to CallSession and VideoProvider.
4. Stop and restart video rendering on pause and resume.
5. Request a keyframe on resume.
6. Keep the SDP state during pause.

## 6. Acceptance Criteria

- A voice call works as before.
- The app starts an outgoing video call from the dialer.
- InCallUI shows the video call state for outgoing and incoming video calls.
- The call uses H.264 or VP8 after SDP negotiation.
- An incoming video call can be answered with two-way video.
- An incoming video call can be answered with receive-only video.
- An incoming video call can be answered as audio-only.
- A local Audio-only action downgrades the video call.
- A remote SDP downgrade stops video and sets the call to audio-only.
- InCallUI denies a local upgrade request.
- The engine denies a remote video request after a downgrade.
- The camera stops on hold, focus loss, downgrade, and call end.
- A network change recovers audio and video on the same call.
- The video switch off removes the video capabilities and disables SIP video.
- Old accounts stay audio-only after the update until the user enables video.
- The build includes the GPL notices and source records.
- No upgrade flow exists in the first release.

## 7. Risks

- FFmpeg and libvpx increase the APK size and the build time.
- Software H.264 and VP8 decode can be slow on low-end devices.
- The preview Surface can be 1x1 on Google Phone. Test with `ANativeWindow_setBuffersGeometry()`.
- The Camera2 foreground service can fail from the background on Android 14 to Android 17.
- A remote video re-INVITE on an audio-only call can cause an invalid SDP answer. Test baresip behavior and patch if necessary.
- The VideoProvider callbacks can arrive after call end. Ignore all late callbacks.
- Paused video needs a TelecomProbe check before release.

## 8. Limitations

- The first release does not support an upgrade from audio-only to video.
- The first release does not support a remote video request after a downgrade.
- A downgraded call stays audio-only until it ends.
- A paused video call is not available until Phase 5.

## 9. Optional Feature: Paused Video

Paused video can work as a local state. It does not use SDP negotiation.
Do not declare `CAPABILITY_CAN_PAUSE_VIDEO` before Phase 5 passes.
See Phase 5 for the work items.
