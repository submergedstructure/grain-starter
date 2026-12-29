(ns app.user-service.core.queries
  (:require [ai.obney.grain.query-processor.interface :refer [defquery]]
            [app.user-service.core.read-models :as reads]
            [app.user-service.interface.schemas]))

(defquery :user pending-external-identity-deletions
  {:authorized? (constantly false)
   :grain.event-model/reads #{:user/external-identity-deletions}}
  "Internal worker query returning pending external AuthProvider identity deletions from :user/external-identity-deletions."
  [{:keys [query] :as ctx}]
  {:query/result (reads/pending-external-identity-deletions ctx query)})
