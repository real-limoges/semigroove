(ns user
  (:require [semigroove.audio.server :as server]))

(defn boot! [] (server/boot!))
