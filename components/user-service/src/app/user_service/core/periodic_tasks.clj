(ns app.user-service.core.periodic-tasks
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.periodic-task.interface :refer [defperiodic]]
            [app.user-service.core.logic :as logic]))

(defperiodic :user retry-external-identity-deletions-tick
  {:schedule {:every 5 :duration :minutes}
   :grain.event-model/produces #{:user/external-identity-deletion-retry-triggered}}
  "Emit a stateless CAS-guarded periodic trigger event every 5 minutes (at most once per period across nodes) to prompt :user/delete-external-identity to retry any pending external AuthProvider deletions."
  [_tenant-id tick]
  (let [period-tag (logic/external-identity-deletion-retry-period-tag tick)]
    {:result/events [(es/->event {:type :user/external-identity-deletion-retry-triggered
                                  :tags #{period-tag}
                                  :body {:tick-at (str tick)}})]
     :result/cas {:types #{:user/external-identity-deletion-retry-triggered}
                  :tags #{period-tag}
                  :limit 1
                  :predicate-fn (fn [history]
                                  (nil? (reduce (fn [_ e] (reduced e)) nil history)))}}))
