(ns build
  "Build a self-contained runnable uberjar for the Grain application."
  (:require [clojure.tools.build.api :as b]))

(def ^:private class-dir "target/classes")
(def ^:private uber-file "target/app.jar")

(defn clean
  "Delete build outputs under target/."
  [_]
  (b/delete {:path "target"}))

(defn uber
  "Assemble target/app.jar containing all Polylith brick sources, resources, and dependencies."
  [_]
  (let [basis (b/create-basis {:project "deps.edn"})]
    (clean nil)
    (b/copy-dir {:src-dirs (vec (:paths basis))
                 :target-dir class-dir})
    (b/uber {:class-dir class-dir
             :uber-file uber-file
             :basis basis
             :conflict-handlers {"data_readers.clj" :append
                                 "data_readers.cljc" :append
                                 "META-INF/services/.*" :append}})
    (println "Built" uber-file)))
