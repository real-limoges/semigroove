(ns semigroove.audio.scheduler
  "The pure scheduler: one state value, a step that advances it, and the
   transformers the REPL swaps in.

   The mixer: any solo wins outright and mutes are ignored; otherwise a track
   sounds unless it is muted. `audible?` decides by mute and solo alone, without
   consulting :tracks, so it answers for live-input tracks such as :midi that
   own no stream.

   A tick: `step` queries every audible track over [cursor, beat at now plus
   the lookahead), moves the cursor to the end of that window, then splits
   pending into due (within the lookahead) and future. Due note-ons on a track
   that is not audible are dropped, so the mixer gates live input too;
   note-offs and releases always pass, so muting mid-note never hangs a voice.
   A track whose stream throws is retired and reported in FAILED, a map of
   track name to exception, so one bad stream can't stop the others. FAILED is
   {} on a clean tick.

   `advance!` publishes a step with one compare-and-set!. When another thread
   wrote in between (a MIDI note, an add-track or set-tempo from the REPL), the
   step is thrown away and rerun on the newer value, so no write is ever lost.

   `retempo` re-anchors :start-nanos so the beat sounding now keeps its
   wall-clock time and every later beat is spaced at the new BPM."
  (:require [semigroove.core.stream :as s]
            [semigroove.core.types :as t]))

(defonce scheduler-state
  (atom {:tempo        120
         :tracks       {}
         :muted        #{}
         :solo         #{}
         :beat         0
         :start-nanos  0
         :pending      []
         :running      false}))

(defn- beat->nanos
  "Absolute wall-clock time of a beat, in nanoseconds since the transport start."
  [start-nanos bpm beat]
  (+ start-nanos (long (* (double beat) (/ 60e9 bpm)))))

(def lookahead-nanos
  "How far ahead of the clock step queries and sends. Trades latency for
   immunity to JVM jitter."
  (* 100 1000000))

(defn nanos->beat
  "The transport beat at wall-clock NANOS: the inverse of beat->nanos. Exact,
   so window edges stay Ratio like every other beat; rationalize lets a
   fractional bpm such as 92.5 stay exact too."
  [start-nanos bpm nanos]
  (/ (* (- nanos start-nanos) (rationalize bpm)) 60000000000))

(defn install-track
  "Bind a stream to a track name, replacing whatever was there."
  [state track stream]
  (assoc-in state [:tracks track] stream))

(defn remove-track
  "Drop a track and scrub every trace of it: its stream, its mute/solo flags, and
   any of its actions still sitting in the pending queue."
  [state track]
  (-> state
      (update :tracks dissoc track)
      (update :muted  disj track)
      (update :solo   disj track)
      (update :pending (fn [p] (filterv #(not= track (:track %)) p)))))

(def ^:private immediately
  "A release's :time-nanos. It sorts ahead of every note, so the next tick fires
   it first; nanoTime can be negative, so zero would not do."
  Long/MIN_VALUE)

(defn retire-track
  "Remove a track and queue the release of its voices. The release fires on the
   tick thread, after every note-on the track already sent, so none of them can
   outlive it."
  [state track]
  (-> (remove-track state track)
      (update :pending conj {:time-nanos immediately :type :release :track track})))

(def ^:private release-everything
  {:time-nanos immediately :type :release-all})

(defn mute-track   "Add a track to the muted set." [state track] (update state :muted (fnil conj #{}) track))
(defn unmute-track "Take a track back out of the muted set." [state track] (update state :muted disj track))
(defn solo-track   "Solo one track; replaces any existing solo rather than adding to it." [state track] (assoc  state :solo #{track}))
(defn unsolo       "Clear solo, so mutes decide again." [state]       (assoc  state :solo #{}))

(defn audible?
  "Whether a track should sound right now, decided by mute and solo alone."
  [{:keys [muted solo]} track]
  (if (seq solo)
    (contains? solo track)
    (not (contains? muted track))))

(defn audible-tracks
  "The stream-owning tracks that should actually sound. Any solo wins outright and
   mutes are ignored; otherwise everything plays except the muted set."
  [{:keys [tracks] :as state}]
  (into {} (filter (fn [[t _]] (audible? state t)) tracks)))

(defn- events->actions
  "Turn queried events into timed :on/:off actions. The :on carries the whole
   control map; the :off needs only the note to find the voice."
  [start-n bpm track events]
  (mapcat
   (fn [e]
     (let [c0 (t/controls (:value e))
           ;; An event's :velocity stands in for :gain unless the map sets its own.
           c  (if (and (:velocity e) (not (contains? c0 :gain)))
                (assoc c0 :gain (:velocity e))
                c0)]
       [{:time-nanos (beat->nanos start-n bpm (-> e :whole :start))
         :type :on  :controls c :track track}
        {:time-nanos (beat->nanos start-n bpm (-> e :whole :end))
         :type :off :note (:note c) :track track}]))
   events))

(defn- track-actions
  "The timed actions one track contributes over [lo, hi), as {:actions [...]},
   or {:failed exception} when its stream throws. The actions are realized here,
   inside the try, so a lazy stream can't throw later on the tick thread."
  [start-n bpm lo hi track stream]
  (try {:actions (doall (events->actions start-n bpm track (s/query stream (t/arc lo hi))))}
       (catch Exception e {:failed e})))

(defn step
  "Pure scheduler tick. Returns [new-state due-actions failed]."
  [state now-nanos]
  (let [bpm          (:tempo state)
        start-n      (:start-nanos state)
        lo           (:beat state)
        ;; The window ends where the clock will be one lookahead from now, so the
        ;; cursor follows wall time; max keeps it from ever moving backward.
        hi           (max lo (nanos->beat start-n bpm (+ now-nanos lookahead-nanos)))
        results      (if (< lo hi)
                       (into {} (map (fn [[track stream]]
                                       [track (track-actions start-n bpm lo hi track stream)]))
                             (audible-tracks state))
                       {})
        failed       (into {} (keep (fn [[track r]] (when (contains? r :failed) [track (:failed r)])))
                           results)
        kept         (reduce retire-track state (keys failed))
        new-actions  (mapcat :actions (vals results))
        all-pending  (sort-by :time-nanos (concat (:pending kept) new-actions))
        cutoff       (+ now-nanos lookahead-nanos)
        [due future] (split-with #(<= (:time-nanos %) cutoff) all-pending)
        due          (filterv #(or (not= :on (:type %)) (audible? kept (:track %)))
                              due)]
    [(assoc kept :beat hi :pending (vec future))
     due
     failed]))

(defn advance!
  "Step the state in STATE-ATOM to NOW-NANOS and publish it with one
   compare-and-set!, retrying on a lost race. Returns [due failed]."
  [state-atom now-nanos]
  (loop []
    (let [old              @state-atom
          [new due failed] (step old now-nanos)]
      (if (compare-and-set! state-atom old new)
        [due failed]
        (recur)))))

(defn start-session
  "STATE reset to a fresh session playing STREAM alone on :main from NOW-NANOS:
   beat 0, no mutes or solos, and :running true. The old session's pending
   notes are dropped and a release of every voice is queued in their place."
  [state stream now-nanos]
  (assoc state
         :tracks      {:main stream}
         :muted       #{}
         :solo        #{}
         :beat        0
         :start-nanos now-nanos
         :pending     [release-everything]
         :running     true))

(defn stop-session
  "STATE with every track and pending note dropped and a release of every voice
   queued. The transport and :running are left alone, so play picks straight
   back up."
  [state]
  (assoc state :tracks {} :pending [release-everything]))

(defn retempo
  "Change tempo without moving the present. Refuses a BPM that isn't positive,
   since the clock divides by it."
  [state bpm now-nanos]
  (when-not (pos? bpm)
    (throw (ex-info (str "tempo must be positive, got " bpm) {:bpm bpm})))
  (let [{:keys [start-nanos tempo]} state
        beat-now (nanos->beat start-nanos tempo now-nanos)]
    (assoc state
           :tempo bpm
           :start-nanos (- now-nanos (long (* (double beat-now) (/ 60e9 bpm)))))))
