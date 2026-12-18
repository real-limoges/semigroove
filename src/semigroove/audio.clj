(ns semigroove.audio
  (:require [overtone.core :refer [kill-server server-connected? ctl kill midi->hz node? node-status]]
            [overtone.sc.dyn-vars :as dyn]
            [semigroove.synthdefs :refer [semigroove-note]]))

;; One voice per (sounding) pitch
;; Just need overtone nodes not raw ids
(defonce ^:private voices (atom {}))

;; Bookkeeping (No Server Needed)

(defn velocity->amp
  "MIDI velocity to amplitude. Just a clamp to [0, 1] for now."
  [v]
  (-> v (max 0.0) (min 1.0)))

;; Lifecycle

(defonce ^:private hook-registered (atom false))

(defn open!
  "Check that a sound server is connected and register the JVM shutdown hook.
   Refuses to boot one, since Overtone's booter cannot start scsynth on Apple
   silicon; semigroove.audio.server/boot! does that."
  []
  (when-not (server-connected?)
    (throw (ex-info "No sound server is connected; call boot! first."
                    {:connected false})))
  (when (compare-and-set! hook-registered false true)
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable (fn [] (kill-server)))))
  :ready)

;; Nodes

(defmacro ^:private quietly
  "Overtone's ctl and kill wait for a loading node and throw on an ended one.
   Neither suits a voice table that can hold both, so send without either; the
   tick thread already gets this from at."
  [& body]
  `(dyn/with-inactive-modification-error :silent
     (dyn/without-node-blocking ~@body)))

(defn- ended?
  "Whether the server has reported NODE gone. Its id may already belong to a
   newer note, so nothing is sent to it."
  [node]
  (and (node? node) (= :destroyed (node-status node))))

(defn- gate-off [node]
  (when-not (ended? node)
    (quietly (ctl node :gate 0))))

(defn- cut [node]
  (when-not (ended? node)
    (quietly (kill node))))

;; Notes

(declare controls->synth-args)

(defn note-on
  "Sound a control map on a track, stealing any node already playing its :note
   there. Voices are keyed [track note], so the same note can ring on two tracks
   at once but never twice on one."
  [track controls]
  (let [note    (:note controls)
        node    (apply semigroove-note (controls->synth-args controls))
        [old _] (swap-vals! voices assoc-in [track note] node)]
    (some-> (get-in old [track note]) cut)
    nil))

(defn- forget [voices track note]
  (if (get-in voices [track note])
    (update voices track dissoc note)
    voices))

(defn note-off
  "Gate off a single note on a track and forget its voice."
  [track note]
  (let [[old _] (swap-vals! voices forget track note)]
    (some-> (get-in old [track note]) gate-off))
  nil)

(defn release-track
  "Gate off every voice on one track and drop the track."
  [track]
  (let [[old _] (swap-vals! voices dissoc track)]
    (run! gate-off (vals (get old track)))))

(defn release-all
  "Gate off every voice on every track. The panic button."
  []
  (let [[old _] (reset-vals! voices {})]
    (run! gate-off (mapcat vals (vals old)))))

(def ^:private default-controls
  {:gain 0.8 :pan 0.0 :wave 0 :cutoff 2000
   :attack 0.01 :decay 0.1 :sustain 0.7 :release 0.3})

(defn controls->synth-args
  "Turn a control map into semigroove-note kwargs, filling gaps from
   default-controls. The one place a control map is interpreted."
  [c]
  (let [{:keys [note gain pan wave cutoff attack decay sustain release]}
        (clojure.core/merge default-controls c)]
    ;; Clamp gain the way velocity->amp always did, so a stray :gain 3 can't blast.
    [:freq (midi->hz note) :amp (velocity->amp gain) :pan pan :wave wave :cutoff cutoff
     :attack attack :decay decay :sustain sustain :release release :gate 1]))
