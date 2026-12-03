(ns active-grafana.grafana-api-integration-test
  (:require [active-grafana.grafana-api :as sut]
            [active-grafana.settings :as settings]
            [active-grafana.examples :as examples]
            [active-grafana.grafana-api-responses :as api-examples]
            [active-grafana.helper :as helper]
            [babashka.http-client  :as http]
            [babashka.process :refer [shell]]
            [clojure.test :as t :refer [deftest testing is]]
            [clojure.string :as str]))

(def ^:dynamic *running-grafana-instances* [])

(defn grafana-container-name [grafana-instance]
  (str "BABASHKA-GRAFANA-INSTANCE__"
       (-> (settings/grafana-instance-url grafana-instance)
           (str/replace #"[:]" "-")
           (str/replace #"[:\/\/]" "-"))))

(defn gf-security-env [var val]
  (str "GF_SECURITY_" (str/upper-case var) "=" val))

(defn grafana-env-admin-user [user-name]
  ;; https://grafana.com/docs/grafana/latest/setup-grafana/configure-grafana/#admin_user
  (gf-security-env "admin_user" user-name))

(defn grafana-env-admin-password [password]
  ;; https://grafana.com/docs/grafana/latest/setup-grafana/configure-grafana/#admin_password
  (gf-security-env "admin_password" password))

(defn exit-ok? [result]
  (zero? (:exit result)))

(defn status-ok? [http-response]
  (= 200 (:status http-response)))

(defn status-created? [http-response]
  (= 201 (:status http-response)))

(defn wait-for-grafana! [attempt grafana-instance]
  (if (> attempt 25)
    (throw (ex-info "Grafana did not become available"
                    {:grafana-instance grafana-instance}))
    (try
      (http/get (str (settings/grafana-instance-url grafana-instance)
                     "/api/health")
                {})
      (println "Grafana is healthy.")
      (catch Exception _
        (Thread/sleep 200)
        (wait-for-grafana! (inc attempt)
                           grafana-instance)))))

(defn create-service-account! [grafana-instance admin-user admin-password]
  (let [response (http/post (str (settings/grafana-instance-url grafana-instance)
                                 "/api/serviceaccounts")
                            {:basic-auth [admin-user admin-password]
                             :headers    {"Content-Type" "application/json"}
                             :body       (helper/clj->json
                                          {:name "api-admin"
                                           :role "Admin"})})]
    (assert (status-created? response) (str "Could not create service account for grafana instance: "
                                            (settings/grafana-instance-url grafana-instance)))
    (-> response (helper/json->clj) (get "id"))))

(defn create-api-token! [grafana-instance service-account-id admin-user admin-password]
  (let [response (http/post (str (settings/grafana-instance-url grafana-instance)
                                 "/api/serviceaccounts/"
                                 service-account-id
                                 "/tokens")
                            {:basic-auth [admin-user admin-password]
                             :headers    {"Content-Type" "application/json"}
                             :body       (helper/clj->json {:name "api-token"})})]
    (assert (status-ok? response) (str "Could not create api token for grafana instance: "
                                       (settings/grafana-instance-url grafana-instance)))
    (-> response (helper/json->clj) (get "key"))))

(defn container-exists? [grafana-instance]
  (let [docker-command ["docker" "container" "inspect" (grafana-container-name grafana-instance)]
        result (apply shell
                      {:out :string
                       :err :string
                       :continue true}
                      docker-command)]
    (exit-ok? result)))

(defn force-remove-container! [grafana-instance]
  (let [docker-remove-command ["docker" "rm" "-f" (grafana-container-name grafana-instance)]
        remove-result         (apply shell docker-remove-command)]
    (if (exit-ok? remove-result)
      (do (println "Grafana instace was teared down successfully")
          remove-result)
      (throw (ex-info "Failed to force remove the grafana instances dpocker container."
                      {:exit                  (:exit remove-result)
                       :remove-result         remove-result
                       :grafana-instance      grafana-instance
                       :docker-remove-command docker-remove-command})))))

(defn create! [grafana-instance endpoint thing disable-provenance?]
  (http/post (str (settings/grafana-instance-url grafana-instance)
                  endpoint)
             {:headers (cond-> {"Content-Type" "application/json"
                                "Accepts"      "application/json"
                                "Authorization"
                                (str "Bearer " (settings/grafana-instance-token grafana-instance))}
                         disable-provenance? (assoc "X-Disable-Provenance" "true"))
              :body    (helper/clj->json thing)}))

(defn seed-data! [& {:keys [grafana-instance
                            folders
                            dashboards
                            panels
                            alerts]
                     :as   _options
                     :or   {folders    []
                            dashboards []
                            panels     []
                            alerts     []}}]
  (let [folder-uid    (:uid (first folders))
        dashboard-uid (:uid (first dashboards))]
    (println (str "Seeding data on the grafana instance using its http api. "
                  "("
                  (settings/grafana-instance-url grafana-instance)
                  ")"))
    (doseq [[idx folder] (map-indexed vector folders)]
      (create! grafana-instance
               "/api/folders"
               (api-examples/make-compact-folder (inc idx) folder)
               false))
    (doseq [[idx panel] (map-indexed vector panels)]
      (create! grafana-instance
               "/api/library-elements"
               (api-examples/make-library-element (inc idx) (assoc panel :folder-uid folder-uid))
               false))
    (doseq [[idx alert] (map-indexed vector alerts)]
      (create! grafana-instance
               "/api/v1/provisioning/alert-rules"
               (api-examples/make-alert-rule
                (inc idx)
                (assoc alert
                       :dashboard-uid dashboard-uid
                       :folder-uid folder-uid))
               true))
    (doseq [dashboard dashboards]
      (create! grafana-instance
               "/api/dashboards/db"
               (sut/make-dashboard-request-body
                dashboard
                folder-uid
                "irrelevant-message"
                true)
               false))))

(defn setup-grafana-instance! [{:keys [grafana-instance
                                       grafana-image
                                       admin-user
                                       admin-password]
                                :as   options}]
  (when (container-exists? grafana-instance)
    (force-remove-container! grafana-instance))
  (let [docker-command ["docker" "run" "-d"
                        "--name" (grafana-container-name grafana-instance)
                        "-p" (str (settings/grafana-instance-port grafana-instance) ":3000")
                        "-e" (grafana-env-admin-user admin-user)
                        "-e" (grafana-env-admin-password admin-password)
                        grafana-image]
        result         (apply shell docker-command)]
    (if (exit-ok? result)
      (do (wait-for-grafana! 1 grafana-instance)
          (let [service-account-id       (create-service-account! grafana-instance admin-user admin-password)
                api-token                (create-api-token! grafana-instance service-account-id admin-user admin-password)
                running-grafana-instance (settings/grafana-instance-token grafana-instance api-token)]
            (println "Grafana instance is running: " (pr-str running-grafana-instance))
            (seed-data! (assoc options :grafana-instance running-grafana-instance))
            running-grafana-instance))
      (throw (ex-info "Failed to start the grafana instance"
                      {:exit-code      (:exit result)
                       :result         result
                       :docker-command docker-command})))))

(defn teardown-grafana-instance! [{:keys [grafana-instance]}]
  (println "Tearing down the following grafana instance: ")
  (println (pr-str grafana-instance))
  (when (exit-ok? (force-remove-container! grafana-instance))
    (println "Grafana instace was teared down successfully")))

(defn with-grafana-instances! [& grafana-instances]
  (fn grafana-instance-fixture [f]
    (println "Setting up grafana instances using docker....")
    (let [running-grafana-instances (mapv setup-grafana-instance! grafana-instances)]
      (println "All grafana instances were set up.")
      (binding [*running-grafana-instances* running-grafana-instances]
        (f)))
    (println "Tearing down docker grafana instances....")
    (run! teardown-grafana-instance! grafana-instances)
    (println "All grafana instances were teared down.")))

(t/use-fixtures :once
  (with-grafana-instances!
    {:grafana-instance (settings/->Grafana-Instance "http://localhost:3002" nil)
     :grafana-image    "grafana/grafana:13.2.4" ;; TODO: This should be part of bb.edn
     :admin-user       "admin"
     :admin-password   "admin-password"
     :folders          examples/folders
     :dashboards       examples/dashboards
     :panels           examples/panels
     :alerts           examples/alerts}))

(deftest get-all-alert-rules-test
  (let [probe (sut/get-all-alert-rules
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*)))]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest get-alert-rule-by-uid-test
  (let [probe (sut/get-alert-rule-by-uid
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               examples/alert-uid)]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest create-alert-rule-test
  (let [alert-rule (api-examples/make-alert-rule 500 {:uid "test-uid"
                                                      :title "My test alert title"
                                                      :folder-uid examples/folder-uid
                                                      :dashboard-uid examples/dashboard-uid})
        probe (sut/create-alert-rule
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               (helper/clj->json alert-rule))]
    (testing "The http response status is created. (http statud code = 201)"
      (is (status-created? probe)))))

(deftest update-alert-rule-test
  (let [alert-rule (api-examples/make-alert-rule 1 {:title         "My updated alert title"
                                                    :folder-uid    examples/folder-uid
                                                    :dashboard-uid examples/dashboard-uid})
        probe      (sut/update-alert-rule
                    (settings/grafana-instance-url (first *running-grafana-instances*))
                    (settings/grafana-instance-token (first *running-grafana-instances*))
                    examples/alert-uid
                    (helper/clj->json alert-rule))]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest get-dashboards-test
  (let [probe (sut/get-dashboards
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*)))]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest get-dashboard-by-uid-test
  (let [probe (sut/get-dashboard-by-uid
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               examples/dashboard-uid)]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest create-update-dashboard-test
  (let [probe (sut/create-update-dashboard
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               (sut/make-dashboard-request-body
                {:title "My new test dashboard"
                 :uid   "my-new-test-dashboard"}
                examples/folder-uid
                "irrelevant-message"
                true))]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest find-dashboards-by-query-test
  (let [query "query"
        probe (sut/find-dashboards-by-query
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               query)]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest get-folders-test
  (let [probe (sut/get-folders
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*)))]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest get-folder-by-folder-uid-test
  (let [probe (sut/get-folder-by-folder-uid
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               examples/folder-uid)]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest find-folders-by-query-test
  (let [query "query"
        probe (sut/find-folders-by-query
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               query)]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest create-folder-test
  (let [probe (sut/create-folder
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               examples/folder-title)]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest get-library-panels-test
  (let [probe (sut/get-library-panels
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*)))]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest get-library-element-by-uid-test
  (let [probe (sut/get-library-element-by-uid
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               examples/panel-uid)]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest create-library-element-test
  (let [probe (sut/create-library-element
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               (api-examples/make-library-element 50 (assoc examples/panel
                                                            :folder-uid examples/folder-uid
                                                            :name "My new library panel"
                                                            :uid "my-new-lib-panel")))]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))

(deftest update-library-element-test
  (let [probe (sut/update-library-element
               (settings/grafana-instance-url (first *running-grafana-instances*))
               (settings/grafana-instance-token (first *running-grafana-instances*))
               examples/panel-uid
               (api-examples/make-library-element 1 (assoc examples/panel
                                                           :folder-uid examples/folder-uid
                                                           :name "My updated library panel")))]
    (testing "The http response status is ok. (http statud code = 200)"
      (is (status-ok? probe)))))
