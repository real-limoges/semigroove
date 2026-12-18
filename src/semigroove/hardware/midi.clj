(ns semigroove.hardware.midi
  "MIDI keyboard input, routed into the scheduler's pending queue.

   Every action is stamped with a real track name, `default-track` unless
   start! is given one. That is what lets keyboard voices steal, gate off, and
   get released independently of the scheduled tracks; without it they key
   under nil, and release-track, drop-track, and remove-track's pending scrub
   can never find them.

   start! matches DEV as a case-insensitive regex against (list-inputs). With
   no argument it picks the first source by name, and never pops the Swing
   chooser that a bare (midi-in) would."
  (:require [semigroove.audio :as a]
            [semigroove.audio.scheduler :as sched]
            [overtone.midi :refer [midi-in midi-sources midi-handle-events]]))

(def default-track
  "Track live MIDI input plays on."
  :midi)

(defn midi->action
  "Converts an overtone.midi event map into a scheduler action on TRACK, or nil
  to ignore. Same shape the scheduler emits: an :on carries
  :controls {:note int :gain double}, an :off carries just :note."
  [track {:keys [note velocity command]}]
  (let [now (System/nanoTime)]
    (cond
      (and (= command :note-on) (pos? velocity))
      {:time-nanos now :type :on :track track
       :controls {:note note :gain (/ velocity 127.0)}}

      (or (= command :note-off)
          (and (= command :note-on) (zero? velocity)))
      {:time-nanos now :type :off :track track :note note}

      :else nil)))

(defn list-inputs
  "Connected MIDI input devices, as [{:name :description}]. Use a :name
   substring with start! to target one."
  []
  (mapv #(select-keys % [:name :description]) (midi-sources)))

;; lifecycle

(defonce ^:private input (atom nil))

(defn- close-input!
  "Detach and close an input opened with overtone.midi/midi-in: its
   transmitter, then the device."
  [{:keys [^javax.sound.midi.Transmitter transmitter
           ^javax.sound.midi.MidiDevice device]}]
  (.close transmitter)
  (.close device))

(declare stop!)

(defn start!
  "Open the MIDI input named by DEV, a name substring, and route its notes onto
   TRACK. Throws unless scsynth is connected."
  ([] (start! (-> (midi-sources) first :name) default-track))
  ([dev] (start! dev default-track))
  ([dev track]
   (stop!)
   (a/open!)
   (let [device (midi-in dev)]         ; dev is always a name string here
     (midi-handle-events device
                         (fn [event]
                           (when-let [action (midi->action track event)]
                             (swap! sched/scheduler-state update :pending conj action))))
     (reset! input device)
     :started)))

(defn stop!
  "Detach the handler and close the MIDI input device."
  []
  (let [[old _] (reset-vals! input nil)]
    (some-> old close-input!))
  :stopped)