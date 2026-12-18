(ns semigroove.audio-test
  (:require [clojure.test :refer [deftest is]]
            [overtone.core]
            [semigroove.audio :as a]
            [semigroove.synthdefs]))

(deftest velocity->amp-clamps
  (is (= 0.5 (a/velocity->amp 0.5)))
  (is (= 1.0 (a/velocity->amp 1.7)) "clamps above 1")
  (is (= 0.0 (a/velocity->amp -0.3)) "clamps below 0"))

(deftest controls->synth-args-fills-defaults
  (let [args (apply hash-map (a/controls->synth-args {:note 69 :cutoff 500}))]
    (is (== 440.0 (:freq args)))
    (is (== 500 (:cutoff args)))
    (is (== 0.8 (:amp args)))
    (is (== 0.0 (:pan args)))))

(deftest controls->synth-args-clamps-gain
  (is (== 1.0 (:amp (apply hash-map (a/controls->synth-args {:note 60 :gain 3}))))))

;; Synth calls are stubbed (a node is just a counter), so this checks the voice
;; bookkeeping without a running scsynth.
(deftest note-on-steals-within-a-track-only
  (let [voices @#'a/voices
        nodes  (atom 0)
        killed (atom [])]
    (reset! voices {})
    (with-redefs [semigroove.synthdefs/semigroove-note (fn [& _] (swap! nodes inc))
                  overtone.core/kill                   (fn [n] (swap! killed conj n))]
      (a/note-on :a {:note 60})
      (a/note-on :b {:note 60})
      (is (empty? @killed) "same note on another track does not steal")
      (a/note-on :a {:note 60 :gain 0.5})
      (is (= [1] @killed) "same note on the same track steals the old node")
      (is (= {:a {60 3} :b {60 2}} @voices)))
    (reset! voices {})))

;; Node 1 has ended behind the table's back, the way Overtone's stop or a
;; scsynth restart leaves it; Overtone throws on any message to it.
(deftest a-dead-node-never-jams-the-table
  (let [voices @#'a/voices
        sent   (atom [])
        send!  (fn [n & _] (if (= 1 n) (throw (Exception. "inactive node")) (swap! sent conj n)))]
    (with-redefs [semigroove.synthdefs/semigroove-note (constantly 2)
                  semigroove.audio/ended?              #(= 1 %)
                  overtone.core/kill                   send!
                  overtone.core/ctl                    send!]
      (reset! voices {:a {60 1 62 1} :b {64 1}})
      (a/note-on :a {:note 60})
      (is (= 2 (get-in @voices [:a 60])) "the new node is recorded")
      (a/note-off :a 62)
      (is (= {60 2} (:a @voices)) "the dead voice is forgotten")
      (a/release-all)
      (is (= {} @voices))
      (is (= [2] @sent) "only the live node was gated"))
    (reset! voices {})))
