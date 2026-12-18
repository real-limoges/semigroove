(ns semigroove.core.types-test
  (:require [clojure.test :refer [deftest is testing]]
            [semigroove.core.types :as t]))

(deftest arc-construction
  (testing "arcs are construccted properly")
  (let [a (t/arc 0 4)]
    (is (= 0 (:start a)))
    (is (= 4 (:end a)))
    (is (= 4 (t/arc-length a)))))

(deftest shift-and-scale-arc
  (testing "scales and shifts arc properly")
  (is (= {:start 2 :end 6} (t/shift-arc 2 (t/arc 0 4))))
  (is (= {:start 0 :end 8} (t/scale-arc 2 (t/arc 0 4)))))

(deftest notes-builds-events
  (testing "notes build events as expected")
  (let [evs (t/notes [60 62 64])]
    (is (= 3 (count evs)))
    (is (= [60 62 64] (mapv :value evs)))
    (is (= [0 1 2] (mapv #(-> % :whole :start) evs)))))

(deftest beats-stay-ratio
  (testing "ratio arithmetic doesn't demote to double")
  (let [a (t/scale-arc 1/3 (t/arc 0 1))]
    (is (= 1/3 (:end a)))
    (is (ratio? (:end a)))))

(deftest event-carries-velocity
  (testing "explicit velocity round-trips"
    (let [e (t/event (t/arc 0 1) 60 0.7)]
      (is (= 0.7 (:velocity e)))))
  (testing "no velocity unless given, so the audio default gain applies"
    (let [e (t/event (t/arc 0 1) 60)]
      (is (not (contains? e :velocity))))))

(deftest notes-map-form
  (testing "a control map is the value, untouched"
    (let [evs (t/notes [{:note 60 :gain 0.3} 64])]
      (is (= [{:note 60 :gain 0.3} 64] (mapv :value evs)))
      (is (= [0 1] (mapv #(-> % :whole :start) evs))))))

(deftest controls-coercion
  (is (= {:note 60} (t/controls 60)))
  (is (= {:note 60 :gain 0.5} (t/controls {:note 60 :gain 0.5})))
  (testing "notes keeps a full control map as the value"
    (is (= {:note 60 :cutoff 800}
           (:value (first (t/notes [{:note 60 :cutoff 800}])))))))
