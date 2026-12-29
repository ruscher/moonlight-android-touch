# 12 — Players: conversations, calls and screens

**Players** lets the people of a game write, call and show a screen to each other,
between this app and Big Remote Play on Linux or between two phones, with or without a
stream.

The contract is **version 1** and has one description, in the desktop repository:
[02 — Arquitetura e protocolo](https://github.com/ruscher/big-remote-play/blob/main/docs/comunicacao/02-arquitetura-e-protocolo.md)
(Portuguese). Both programs run the same vectors; here they are
`app/src/test/resources/players-protocol.json`, a copy of the desktop's
`tests/fixtures/players-protocol.json`. A change starts there and is copied here.

## Where it is

| Part | Class in `com.limelight.brp.players` |
| --- | --- |
| Contract, TLS identity, connections | `Protocol`, `Identity`, `Link`, `Contact` |
| Players, messages, queue | `Store`, `Chat` |
| Who is in the call | `CallHost`, `CallClient` |
| Voice, camera, screen | `RtcMedia` (org.webrtc), `CallAudio` |
| One session per process | `PlayersHub`, over `Players` |
| Foreground service and notices | `PlayersCallService`, `PlayersNotices` |
| Pages, shared by both places | `PlayersView` and the `*Page` classes |
| Over a stream | `StreamPlayers`, opened from `StreamControlCenter` |

`Game` only owns the picture of the panel. The session, the call and its service live
outside it, so ending the stream keeps the call and ending the call keeps the stream.

## Rules that are easy to break

- Text, Enter and gestures of the panel never reach the computer. Opening it releases
  what is pressed in the game.
- `PlayersActivity` is not exported: answering a call comes in its intent. Only the
  alias for `brpplayers://invite/…` is, and it only fills the invitation in.
- The screen consent is asked every time (`PlayersConsentActivity`). Its result is used
  once, the service is in the foreground with `mediaProjection` first, and the callback
  is registered before the virtual display exists.
- Each foreground service type is declared only while its device is in use.
- A ringing call is posted once: posting it again makes Android 16 drop its heads-up.
  Messages have their own notification group, or a call is silenced with them.
- The device key is in the Android Keystore; history is in `getNoBackupFilesDir()`.
- org.webrtc is loaded at the first call, by one thread at a time (`RtcMedia.load`): two at
  once end the process.
- A call only borrows the sound. Music that starts plays lower beside it. A phone call
  takes it: the microphone closes, voices stop, and both come back afterwards.
- A muted microphone is closed, not only silent: org.webrtc records for a line that has
  no track, so `RtcMedia` also tells the line not to send.
- A microphone that fails to open leaves a mark in org.webrtc that ends the process at the
  next attempt. `RtcMedia.forgetStart` clears it in a private field of version 150: after
  updating the library, run the device tests on Android 8.

## Permissions

| Permission | Asked when |
| --- | --- |
| Microphone | the person calls or answers with voice |
| Camera | the person turns the camera on or reads a QR code |
| Notifications (13+) | Players is turned on |
| Screen | each time, by Android itself |

Refusing one keeps everything else. There is no overlay permission.

## Limits

- Android 8 or newer. On older versions the page says so and the rest works.
- Before Android 10 one app records at a time: while another one has the microphone, a
  call goes on muted and says why.
- No push service: with the app closed, calls arrive only with **Stay reachable behind
  other apps**, and Android can delay them while the phone rests.
- On a locked phone a call is a notification, not a full-screen page.
- The sound of the phone is not sent with its screen.
- A call beside a real stream was tested on the emulator only, without its microphone:
  the emulator's sound fails under a stream. See below.

## Tests

```sh
./gradlew :app:testNonRootDebugUnitTest :app:lintNonRootDebug :app:assembleNonRootDebug
./gradlew :app:connectedNonRootDebugAndroidTest   # emulator or test phone, Android 8+
```

They pass on emulators with Android 8 and 16; the parts with
three people and over a stream need Android 10.
On Android 5 the app opens and Players explains what it needs.

The app is distributed after R8, which removes what it cannot see being used: org.webrtc
calls some classes only from native code. Make a call in the release APK too; the debug
one proves nothing about it.

The device tests use a second identity in the same phone (`LabPhone`) and a stand-in for
the stream (`StandInStream`), so they need no computer. `tests/players_android_lab.py`
of the desktop repository runs a whole conversation and call between the two programs.

The full matrix, with what was measured, is in the desktop repository:
[07 — Testes e desempenho](https://github.com/ruscher/big-remote-play/blob/main/docs/comunicacao/07-testes-e-desempenho.md).

### On a real phone (not yet run)

These passed on the emulator, with simulated phone calls, screen and camera. A phone still
has to show:

- [ ] An invitation's QR code read by its own camera.
- [ ] A call during a real stream, speaking into the phone: the game keeps its frame rate.
- [ ] A phone call during a call: the microphone closes and comes back.
- [ ] Bluetooth headset: voices move to it and back.
- [ ] Screen off, then a call with **Stay reachable** on.
- [ ] TalkBack through an invitation, a message and a call, by someone who uses it.
