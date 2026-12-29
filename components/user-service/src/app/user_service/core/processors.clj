(ns app.user-service.core.processors
  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]
            [clojure.string :as str]
            [app.auth-provider.interface :as auth-provider]
            [app.user-service.core.commands :as commands]
            [app.user-service.core.read-models :as reads])
  (:import [java.util.logging Logger]))

(def ^:private processor-logger
  (Logger/getLogger "app.user-service.core.processors"))

(defn delete-pending-external-identities!
  "Remove pending external AuthProvider identities for permanently deleted Accounts,
   confirming each succeeded or already-absent deletion via :user/record-external-identity-deleted
   while propagating transient AuthProvider or command anomalies so Grain records effect failure
   and leaves unconfirmed items durably pending for automatic periodic retry."
  [ctx deletions]
  (when-let [provider (:auth/provider ctx)]
    (let [first-failure
          (reduce
           (fn [failure {:keys [user-id provider-user-id]}]
             (if-not (and (uuid? user-id)
                          (string? provider-user-id)
                          (not (str/blank? provider-user-id)))
               failure
               (try
                 (let [del-res (auth-provider/delete-user! provider provider-user-id)]
                   (if-not (:deleted del-res)
                     (or failure
                         (ex-info "AuthProvider did not confirm external identity deletion."
                                  {:user-id user-id
                                   :provider-user-id provider-user-id}))
                     (let [cmd-res (commands/record-external-identity-deleted!
                                    ctx
                                    {:user-id user-id
                                     :provider-user-id provider-user-id})
                           anomaly (:cognitect.anomalies/category cmd-res)]
                       (if (and anomaly
                                (not (contains? #{:cognitect.anomalies/conflict
                                                  :cognitect.anomalies/not-found}
                                                anomaly)))
                         (do
                           (.warning ^Logger processor-logger
                                     (str "external-identity-deletion-record-failed"
                                          " user_id=" user-id
                                          " category=" (name anomaly)))
                           (or failure
                               (ex-info "Failed to record external identity deletion."
                                        {:user-id user-id
                                         :anomaly cmd-res})))
                         failure))))
                 (catch Exception ex
                   (or failure ex)))))
           nil
           deletions)]
      (when first-failure
        (throw first-failure)))))

(defprocessor :user delete-external-identity
  {:topics #{:user/deleted
             :user/external-identity-deletion-retry-triggered}
   :grain.event-model/reads #{:user/pending-external-identity-deletions}
   :grain.event-model/produces #{:user/record-external-identity-deleted}}
  "Single-owner post-commit external AuthProvider identity deletion automation using Grain todo-processor-v2 :result/effect + :result/checkpoint :after semantics; acknowledges idle triggers with {} when no deletions are pending."
  [ctx]
  (let [{:keys [deletions]} (reads/pending-external-identity-deletions ctx {:limit 100})]
    (if (seq deletions)
      {:result/effect (fn []
                        (delete-pending-external-identities! ctx deletions))
       :result/checkpoint :after}
      {})))
