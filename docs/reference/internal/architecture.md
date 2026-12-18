# Architecture

Reference doc for Semigroove's design.
Ported from Funktor's `docs/architecture.md` with Clojure and Overtone idioms substituted.
Read this before any structural change.

Synthesis runs in `scsynth`.
Clojure owns the pattern DSL, scheduler, REPL session, MIDI input, and Launchpad grid.
Sample-level DSP is `scsynth`'s job.

## Namespace Layers

Each namespace depends only on the ones its arrows reach.
An arrow points from a namespace to one it requires.
Every namespace below is built, including the grid's sequencer, instrument, and scene modes.

The effectful namespaces sit on top of a pure core:

```mermaid
flowchart TB
    toddler["toddler"]
    binding["grid.binding"]
    live["live"]
    server["audio.server"]
    midi["hardware.midi"]
    launchpad["hardware.launchpad"]
    audio["audio"]
    synthdefs["synthdefs"]

    toddler --> server
    toddler --> binding
    toddler --> synthdefs
    binding --> live
    binding --> launchpad
    binding --> audio
    live --> midi
    live --> audio
    server --> audio
    server --> synthdefs
    midi --> audio
    audio --> synthdefs
```

The diagram leaves out the arrows into the pure core in the next diagram.
`grid.binding` reaches `grid`, `audio.scheduler`, and `core.stream`; `live` reaches `audio.scheduler` and `core.stream`; `hardware.midi` reaches `audio.scheduler`; `audio.server` reaches `wait`.

The pure core needs no Overtone:

```mermaid
flowchart TB
    grid["grid"]
    scheduler["audio.scheduler"]
    harmony["harmony"]
    stream["core.stream"]
    types["core.types"]

    grid --> harmony
    grid --> stream
    grid --> types
    scheduler --> stream
    scheduler --> types
    harmony --> stream
    harmony --> types
    stream --> types
```

`core.transform`, `harmony.analysis`, `harmony.voicing`, and `generative.*` build on `core.stream`, `core.types`, and `harmony` the same way, and nothing on top requires them.
`wait` requires nothing.

- `semigroove.toddler`: the `clj -M:toddler` entry point; boots the server, adds the limiter, and waits for a Launchpad.
- `semigroove.grid.binding`: Launchpad wiring for the sequencer, instrument, and scene modes, the volume column, and the mode buttons.
- `semigroove.live`: the REPL surface (`play`, `stop`, `set-tempo`, `add-track`, `drop-track`, `tracks`, mute and solo, `start-midi`) and the tick loop.
- `semigroove.audio.server`: `boot!` spawns `scsynth`, connects Overtone, and calls `semigroove.audio/open!`.
- `semigroove.hardware.midi`: MIDI keyboard input, swapped straight into the scheduler's pending queue.
- `semigroove.hardware.launchpad`: Mk3 SysEx, LED writes, `close-ports!`, and the pure note-to-pad translation.
- `semigroove.audio`: the voice table (`open!`, `note-on`, `note-off`, `release-track`, `release-all`) over Overtone.
- `semigroove.synthdefs`: the `semigroove-note` and `master-limiter` synths.
- `semigroove.grid`: pads, colors, scales, held pads, the volume ladder, and scenes, as pure data.
- `semigroove.audio.scheduler`: the pure `step`, `advance!` (a compare-and-set publish), and the session transformers.
- `semigroove.core.stream`: arc to events (`periodic`, `cat`, `stack`, `slow`, `fast`, `shift`).
- `semigroove.core.types`: beat (ratio), arc, event.

## Runtime Model

`semigroove.audio.server/boot!` brings up `scsynth` and connects Overtone.
A `(play stream)` call then starts one scheduler thread that talks to `scsynth` through Overtone's OSC layer.
`play` calls `semigroove.audio/open!` first, which throws "call boot! first" when no server is connected.

    REPL                       Scheduler thread          scsynth (OS process)
    ─────────────────────────────────────────────────────────────────────────
    (boot!) ─────────────────────────UDP socket────────> 127.0.0.1:57110
    (play stream)                                            │
      ├─ open!: refuse unless a server is connected          │
      ├─ swap start-session into scheduler-state             │
      └─ (future (tick-loop)) ──> tick loop                  │
                                │                            │
                                │  every ~10ms, sending      │
                                │  ahead by latency L:       │
                                │   1. now=(System/nanoTime) │
                                │   2. query stream window   │
                                │      [cursor .. now+L)     │
                                │   3. beats→secs            │
                                │   4. emit timestamped ─────┼── (at t)  /s_new freq amp
                                │      OSC bundles ──────────┼── (at t') /n_set id gate 0
                                │   5. advance cursor; sleep │   /n_free id (steal)
                                ▼                            ▼  scsynth fires each bundle
                            atom scheduler-state         at its own timestamp; JVM
                            (cursor, pending actions)    jitter within L is absorbed

The scheduler sends ahead, not just in time.
Each tick queries a window that reaches `L` (`lookahead-nanos`, 100 ms) into the future, converts beats to seconds, and ships timestamped OSC bundles with Overtone's `at`.
`scsynth` plays each at its own timestamp.
A just-in-time `/s_new` on each due event would instead expose every onset to JVM scheduling jitter; the bundle-ahead model is what keeps timing tight.
`L` trades latency for jitter immunity: large enough to cover a GC pause and a few ticks, small enough that live MIDI and grid input still feels responsive.

Releases ride the same queue.
`start-session` queues a `{:type :release-all}` action, and `retire-track` (behind `drop-track` and a failed stream) queues `{:type :release :track t}`.
Both sort ahead of every note, so the next tick fires them first.
The tick thread stamps a release one lookahead from now, so it always reaches the server after every note-on that thread already sent.

State coordination uses atoms, not Haskell TVars.
STM-grade transactions weren't load-bearing in Funktor, and one atom per piece of state is simpler.
`scheduler-state` has several writers (the tick loop, the REPL, the MIDI handler, grid handlers), so every write publishes a whole new value.
Most writers use `swap!`.
The tick loop's step also returns the actions due, so `semigroove.audio.scheduler/advance!` publishes it with `compare-and-set!` and reruns the step when another write landed first; nothing written mid-tick is lost.
A track whose stream throws is retired by `step` and named on the REPL, and the other tracks keep playing.

- **`scheduler-state` (atom in `semigroove.audio.scheduler`):** tempo, tracks, mute and solo sets, transport beat, pending actions, and whether the tick loop runs.
  Written by `play`, `stop`, `set-tempo`, `add-track`, `drop-track`, grid handlers, the MIDI handler, and the tick loop.
- **`voices` (atom in `semigroove.audio`):** `{track {note node}}`, Overtone node objects keyed by track and then pitch.
- **`grid-state` and `launchpad` (atoms in `semigroove.grid.binding`):** the grid's mode, layout, held pads, and scenes, and the open Launchpad ports or nil.

A REPL session survives evaluations natively, so there is no session handle and no `foreign-store` equivalent.

### Voices

The same pitch can ring on two tracks at once but never twice on one.
`note-on` records the new node with `swap-vals!` and then cuts the node it replaced, so a racing writer never loses track of a node.
`note-off`, `release-track`, and `release-all` take their voices out of the table atomically and then gate them off.
A node the server has already reported ended is skipped, since its id may belong to a newer note.
These calls run with Overtone's inactive-node errors and node blocking suppressed, because the table can hold both loading and ended nodes.

### Process Lifecycle

`semigroove.audio/open!` registers a JVM shutdown hook on its first successful call:

``` clojure
(.addShutdownHook (Runtime/getRuntime)
  (Thread. ^Runnable (fn [] (kill-server))))
```

The hook is guarded by a `compare-and-set!` on `hook-registered`, so it is registered at most once per JVM.
Without it, a JVM crash leaves an orphaned `scsynth` holding port 57110, and the next boot fails with "address in use".
`pkill scsynth` is the manual recovery.

I put the hook in `semigroove.audio` rather than `semigroove.live`, since the audio facade is what talks to the server.

## Key Design Decisions

### Native Ratios for Beats

Clojure has `clojure.lang.Ratio` built in.
Triplets are literally `1/3` in source code:

``` clojure
(def triplet-eighth 1/12)   ;; reads as a Ratio, not a Double
```

Convert to seconds only at the audio boundary (scheduler to OSC bundle).

### Stream as an Arc-Indexed Query Function

A stream is just a function from an arc to a seq of events.
`periodic` loops an event vector forever:

``` clojure
(defn periodic
  [period events]
  (if-not (pos? period)
    (silence)
    (fn [{:keys [start end]}]
      (let [start-cycle (long (Math/floor (/ start period)))
            end-cycle   (long (Math/ceil  (/ end   period)))]
        (for [n (range start-cycle end-cycle)
              e  events
              :let [shifted (t/shift-event (* n period) e)
                    s-abs   (-> shifted :part :start)]
              :when (and (>= s-abs start) (< s-abs end))]
          shifted)))))
```

The cycle bounds go through doubles, but only as whole cycle counts; every beat is the cycle times `period`, so it stays a Ratio.

It is not a lazy seq of the whole future.
The scheduler asks for the events whose `:part :start` falls in this arc each tick and gets back exactly those.
No unused future event is materialized.

Smart constructors `periodic`, `cat`, `stack`, `slow`, and `fast` mirror Funktor's `Funktor.Core.Stream`.
The algebra is the gem, and it is language-independent.

### Synthesis Lives in `scsynth`

Voice pool, oscillators, envelopes, and filters all run inside `scsynth`.
Overtone's `defsynth` compiles Clojure to a SuperCollider synthdef and ships it to the server.
Semigroove calls `(semigroove-note :freq f :amp a ...)` to spawn a node and `(ctl node :gate 0)` to release it; `EnvGen :action FREE` runs the release tail and frees the node.

I don't keep Haskell-style `Funktor.Audio.Timbre` records.
Overtone synth defs are first-class values, so a timbre is just a control map that `controls->synth-args` fills from defaults.

### Out-of-Band MIDI Routing

`semigroove.hardware.midi/start!` hands Overtone's MIDI receiver a handler that turns each note into an action and swaps it straight into `scheduler-state`'s `:pending`.
The action is stamped with the current time, so the next tick fires it.
The scheduler tick never blocks on MIDI, and there is no channel or router thread in between.

This replaces Funktor's `PortMidi → TQueue → enqueueImmediate` pattern with one atom.

### Monotonic Clock

`(System/nanoTime)` for scheduling.
Immune to wall-clock jumps (NTP, DST).

### No Reload Machinery

This is the big one.
Funktor needed `foreign-store` and `fsnotify` to survive GHCi `:reload`.
Clojure's REPL is the live image: redefining a `defn` rebinds its var in place while the scheduler thread keeps running.
No persistence layer is needed.

There is one hot-swap mechanism, though, and it goes through the atom, not the var.
The scheduler reads the current streams from `scheduler-state` every tick; it does not close over a stream var.
To change what's playing, build the new stream and `swap!` it into `scheduler-state`, which is all `play`, `add-track`, grid handlers, and the MIDI handler do.
So "re-eval the stream and hear it" is really "re-eval, then `add-track` (or `play`) to swap the new value in."
Closing over a stream var's value at `play` time would make redefinition a silent no-op.

`live/play` is not a hot-swap.
It resets the session to a single `:main` track, moves the transport to beat 0, and queues a release of every voice.
Swapping one stream without a restart goes through `live/add-track`, which replaces a named track's stream and leaves the transport alone; the sequencer and scene modes use it.
Each scheduler tick queries from its cursor up to the wall-clock beat plus the lookahead and no further, so a track added mid-session is heard within about one lookahead.

The entire `Funktor.Live.Reload` namespace simply has no Semigroove equivalent.

## Constraints

- Macros are welcome, and encouraged where they sharpen the live-coding surface.
  This is a Lisp; reach for a macro when it makes the change-make-hear loop terser or safer.
  Funktor's "boring Haskell" constraint was Haskell's; it does not carry over here.
- One REPL session per work session: the design assumes a long-running JVM.
  Don't add features that require restarting the JVM.
- Pure namespaces never require effectful ones.
  Effects live in `semigroove.audio`, `semigroove.audio.server`, `semigroove.synthdefs`, `semigroove.hardware.*`, `semigroove.live`, `semigroove.grid.binding`, and `semigroove.toddler`.
- Every pure namespace has a `test/semigroove/.../X_test.clj` spec, and so do `semigroove.audio`, `semigroove.hardware.midi`, and `semigroove.hardware.launchpad`.
  `semigroove.live`, `semigroove.grid.binding`, `semigroove.audio.server`, `semigroove.synthdefs`, and `semigroove.toddler` have none.
  `clojure.test` is enough; no need for kaocha or midje unless it earns its keep.
