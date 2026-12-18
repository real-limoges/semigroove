(ns semigroove.live
  "The REPL surface and the tick loop that drives the scheduler.

  The tick loop ticks, sleeps 10 ms, and repeats on its own future until
  :running goes false. If anything escapes a tick, the loop marks itself
  stopped before it dies, so the next play starts a fresh one instead of
  waiting on a loop that is gone.

  Timestamps: the scheduler counts in System/nanoTime, and Overtone's `at`
  wants epoch milliseconds. (target - nanoTime) is the time until the event,
  and adding it to the current epoch ms gives the wall time the OSC bundle
  should fire.

  Releases: every note-on the tick thread already sent is stamped at most one
  lookahead past its own tick, so a release stamped one lookahead from now
  lands after each of those nodes starts.

  Muting takes effect on the next tick: the scheduler drops every note-on on a
  muted track, including live input on the :midi track. Voices already
  sounding ring until their own note-off, so muting mid-note never hangs a
  voice."
  (:require [semigroove.audio.scheduler :as sched]
            [semigroove.audio :as a]
            [semigroove.core.stream :as s]
            [semigroove.hardware.midi :as midi]
            [overtone.core :refer [at]]))

(defn- nanos->epoch-ms
  "Map a scheduler timestamp (System/nanoTime) into the epoch milliseconds
  Overtone's `at` expects."
  [target-nanos]
  (+ (System/currentTimeMillis)
     (/ (- target-nanos (System/nanoTime)) 1e6)))

(defn- release-ms
  "When a release fired now should reach the server: one lookahead from now."
  []
  (nanos->epoch-ms (+ (System/nanoTime) sched/lookahead-nanos)))

(defn- fire-action!
  "Schedule one action with Overtone's `at`, converting the scheduler's
  monotonic-nanos timestamp into the wall-clock ms `at` expects."
  [{:keys [type track controls note time-nanos]}]
  (case type
    :on          (at (nanos->epoch-ms time-nanos) (a/note-on  track controls))
    :off         (at (nanos->epoch-ms time-nanos) (a/note-off track note))
    :release     (at (release-ms) (a/release-track track))
    :release-all (at (release-ms) (a/release-all))))

(defn- report-failed!
  "Say which tracks the scheduler retired because their streams threw."
  [failed]
  (doseq [[track e] failed]
    (println "dropped track" track "because its stream threw:" (.getMessage ^Exception e))))

(defn- tick
  "One heartbeat: advance the scheduler to now, drop failed tracks, and fire
  everything due."
  []
  (let [[due failed] (sched/advance! sched/scheduler-state (System/nanoTime))]
    (report-failed! failed)
    (doseq [action due]
      (try (fire-action! action)
           (catch Exception e
             (println "scheduler fire-action! error:" (.getMessage e)))))))

(defn- tick-loop
  "The scheduler heartbeat: tick every 10 ms until :running goes false."
  []
  (try
    (loop []
      (when (:running @sched/scheduler-state)
        (tick)
        (Thread/sleep 10)
        (recur)))
    (catch Throwable e
      (swap! sched/scheduler-state assoc :running false)
      (println "tick loop stopped:" (.getMessage e) "; call play to restart it"))))

(defn play
  "Play STREAM as the whole session on the :main track, releasing every current
  voice and resetting the transport first. This wipes any other tracks and the
  mute/solo state; layer extra streams on afterward with add-track."
  [stream]
  (a/open!)
  (let [[old _] (swap-vals! sched/scheduler-state sched/start-session stream (System/nanoTime))]
    ;; One swap both resets the session and claims :running, so two callers
    ;; racing here can't start two loops.
    (when-not (:running old)
      (future (tick-loop))))
  :playing)

(defn stop
  "Clear every track and release every voice. Leaves the tick-loop running, so
  play picks straight back up."
  []
  (let [state (swap! sched/scheduler-state sched/stop-session)]
    ;; With no tick loop, nothing fires the queued release and nothing races it.
    (when-not (:running state) (a/release-all)))
  :stopped)

(defn set-tempo
  "Changes BPM from the present beat on. Takes effect within the lookahead."
  [bpm]
  (swap! sched/scheduler-state sched/retempo bpm (System/nanoTime))
  bpm)

;; Tracks and mixer
;; Pure state transformers live in semigroove.audio.scheduler; these are the
;; imperative surface you drive by hand.

(defn add-track
  "Layer a named stream onto the running session, leaving the other tracks and
  the transport alone. Replaces whatever was on NAME."
  [name stream]
  (swap! sched/scheduler-state sched/install-track name stream)
  name)

(defn drop-track
  "Remove a named track and gate off whatever it was still sounding."
  [name]
  (let [state (swap! sched/scheduler-state sched/retire-track name)]
    (when-not (:running state) (a/release-track name)))
  name)

(defn tracks
  "The names of the tracks installed in the running session."
  []
  (keys (:tracks @sched/scheduler-state)))

(defn mute
  "Mute a track from the next tick on. Voices already sounding ring until their
  own note-off."
  [track]
  (swap! sched/scheduler-state sched/mute-track track)
  track)

(defn unmute
  "Unmute a track; scheduling resumes on the next tick."
  [track]
  (swap! sched/scheduler-state sched/unmute-track track)
  track)

(defn solo
  "Solo one track: everything else drops out until unsolo. Replaces any existing
  solo rather than adding to it."
  [track]
  (swap! sched/scheduler-state sched/solo-track track)
  track)

(defn unsolo
  "Clear the solo, so mutes decide again."
  []
  (swap! sched/scheduler-state sched/unsolo)
  :unsoloed)

;; MIDI control surface

(defn list-midi-inputs
  "Print connected MIDI input devices. Use a name substring with start-midi."
  []
  (let [devs (midi/list-inputs)]
    (if (empty? devs)
      (println "No MIDI input devices found.")
      (doseq [{:keys [name description]} devs]
        (println (str "  " name (when description (str "  (" description ")"))))))
    devs))

(defn start-midi
  "Route a MIDI keyboard into the live pipeline. DEV is an optional name
   substring (see list-midi-inputs). Boots a silent session first if nothing
   is playing, since notes only sound while the tick-loop runs."
  ([] (start-midi nil))
  ([dev]
   (when-not (:running @sched/scheduler-state)
     (play (s/silence)))
   (if dev (midi/start! dev) (midi/start!))
   :midi-started))

(defn stop-midi
  "Tear down MIDI input. Leaves the audio session running."
  []
  (midi/stop!)
  :midi-stopped)
