(ns semigroove.core.types)

;; Arc: Half open interval [start, end)

(defn arc
  "A half open interval [start, end)"
  [start end]
  {:start start :end end})

(defn arc-length
  "How many beats an arc spans."
  [{:keys [start end]}]
  (- end start))

(defn shift-arc
  "Slide an arc forward by offset beats, keeping its length."
  [offset {:keys [start end]}]
  {:start (+ start offset) :end (+ end offset)})

(defn scale-arc
  "Stretch an arc about the origin by k. Both ends scale, so an arc anchored at
   0 stays anchored."
  [k {:keys [start end]}]
  {:start (* start k) :end (* end k)})

;; Event: A value attached to an arc

(defn event
  "An event whose :whole and :part are equal. It carries :velocity only when
   given one, so an unset velocity leaves the audio layer's default gain alone."
  ([arc value]          {:whole arc :part arc :value value})
  ([arc value velocity] (cond-> (event arc value) velocity (assoc :velocity velocity))))

(defn shift-event
  "Slide an event forward by offset beats, moving :whole and :part together."
  [offset e]
  (-> e
      (update :whole #(shift-arc offset %))
      (update :part  #(shift-arc offset %))))

;; Helper for vector of pitches -> vector of events

(defn notes
  "Lay a vector of values out one per beat: value i lands on arc [i, i+1). A bare
   number is a pitch; a map is a control map ({:note 60 :gain 0.5 :cutoff 800})
   and rides through untouched."
  [values]
  (vec (map-indexed (fn [i v] (event (arc i (inc i)) v)) values)))

(defn controls
  "Coerce an event value into a control map. A bare number is shorthand for
   {:note n}, which keeps every pre-control-map stream playing unchanged."
  [v]
  (if (map? v) v {:note v}))
