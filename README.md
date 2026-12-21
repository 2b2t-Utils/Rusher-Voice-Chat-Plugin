# Rusher-Voice-Chat-Plugin
An example of a Rusher Plugin with a simple voice chat module default pointed at existing hosted API for 2b2t

API for self hosting: https://github.com/2b2t-Utils/2B2T-Voice-Chat-API

## Download

Grab the jar for your Minecraft version from the [Releases](../../releases) page:

| Minecraft | Jar |
|---|---|
| 1.21.11 | `2b2tVC-1.1.1+mc1.21.11.jar` |
| 1.21.4 | `2b2tVC-1.1.1+mc1.21.4.jar` |

Put it in `.minecraft/rusherhack/plugins/` and launch with `-Drusherhack.enablePlugins=true`. See RusherHack's
[plugin install guide](https://github.com/RusherDevelopment/rusherhack-plugins?tab=readme-ov-file#installation). Don't
run it next to the VC Mod or the vcrelay shim — two clients logging into the relay as you would kick each other.

## Voice chat

Turn on the **VoiceChat** module (the **Voice** category). Once you're on 2b2t (the main server, not the queue) it
connects to the hosted relay and you hear players near you. The relay is hardcoded; point your own build at a
self-hosted API with the link above.

Voice is end-to-end encrypted: the relay forwards audio it can't decode. This uses your account's Minecraft chat key, so
if chat is turned off for your account (Microsoft account settings), nobody can hear you. The chat key only signs your
voice identity, inside your game: all that's sent is its public half, the same one Minecraft already gives every server
you join. If No Chat Reports is installed, the plugin says so in chat: remove it, or allow chat signing for 2b2t in its
settings. `.vc debug` shows why voice works or doesn't, for you and for each player near you. Everyone needs a 2b2tVC
client from after end-to-end voice (this plugin 1.1.0, VC Mod 0.2.0, Voice Chat Bridge 0.2.0 or the Meteor addon 0.2.0);
older ones can't connect to the relay any more.

| Setting | Default | |
|---|---|---|
| OpenMic | off | off = push to talk; on = transmit whenever your mic hears you |
| PushToTalk | `V` | hold to talk (push-to-talk mode) |
| Threshold | -45 dB | open mic level; lower = more sensitive |
| Whisper | `B` | hold to talk at whisper range (24 blocks), in either mode |
| MicVolume | 100% | microphone gain, 0-400% |
| Volume | 100% | everyone you hear, 0-200% |
| Muted / MuteKey | off / `M` | microphone off; the device is released |
| Deafened / DeafenKey | off / `N` | you hear nobody and nobody hears you |
| Stereo | off | pan voices left/right; off = mono, quieter with distance |
| Microphone / Speaker | system default | pick with `.vc mics` / `.vc mic <n>` |
| StatusMessages | on | relay status lines in chat; errors always show |

**VoiceHud** is a HUD element (drag it in the HUD editor): a status line and a row for everyone you hear, plus you
while you talk.

Commands: `.vc` (status), `.vc mute|unmute <player>`, `.vc volume <player> <0-200>` (saved in
`config/2b2tvc-voice.json`), `.vc mics`, `.vc mic <n>|default`, `.vc speakers`, `.vc speaker <n>|default`,
`.vc reconnect`, `.vc debug`.

## Build

Needs JDK 21 to run Gradle (Gradle 8.11 can't run on newer JDKs, so point `JAVA_HOME` or IntelliJ's *Gradle JVM* at a
JDK 21). Builds for 1.21.11 (default) and 1.21.4:

```bash
./gradlew updateAccessWidener && ./gradlew build                                         # 1.21.11
./gradlew -Pminecraft_version=1.21.4 updateAccessWidener && ./gradlew -Pminecraft_version=1.21.4 build   # 1.21.4
```

On Windows PowerShell use `.\gradlew.bat`. Both jars land in `build/libs/`. The first build downloads Gradle,
Minecraft, the mappings, the RusherHack API and Concentus (Opus).

## How it fits together

```
src/main/java/vcrelay/rusher/
  VoiceChatPlugin.java   registers the module, HUD and command
  VoiceChatModule.java   settings, keys, on/off; drives the session lifecycle
  VoiceHud.java          the voice panel, drawn with RusherHack's renderer
  VoiceCommand.java      .vc
  voice/                 the voice stack: relay link and end-to-end layer, UDP voice, mic/Opus/mixer, codec (relay
                         URL hardcoded in VoiceClient.java). One Minecraft-facing class, McBridge.java, serves both
                         1.21.4 and 1.21.11.
```

Opus is [Concentus](https://github.com/jaredmdobson/concentus) (pure Java, BSD), merged into the plugin jar. Audio
goes through `javax.sound`, independent of the game's OpenAL.

## License

MIT, see [LICENSE](LICENSE).
