(ns cider-ci-mcp.server
  "MCP server (stdio, JSON-RPC) for the Cider-CI v6 API."
  (:require
   [babashka.http-client :as http]
   [babashka.process :as process]
   [cheshire.core :as json]
   [clojure.string :as str])
  (:import
   [java.net URLEncoder]))

(def protocol-version "2025-06-18")

(def base-url
  (-> (or (System/getenv "CIDER_CI_URL") "https://ci.zhdk.cider-ci.com")
      (str/replace #"/+$" "")))

(def max-chars 60000)

(defn- log [& xs]
  (binding [*out* *err*]
    (apply println "[cider-ci-mcp]" xs)))

(def op-environment
  (or (System/getenv "CIDER_CI_OP_ENVIRONMENT") "DEV"))

(defn- fetch-token
  "CI_TOKEN from the env var (manual runs) or the 1Password Environment."
  []
  (or (not-empty (System/getenv "CI_TOKEN"))
      (let [{:keys [exit out err]}
            (process/shell {:out :string :err :string :continue true}
                           "op" "environment" "secret" "get" "CI_TOKEN"
                           "--environment" op-environment
                           "--reveal" "--format" "json")]
        (when-not (zero? exit)
          (throw (ex-info (str "op failed: " (str/trim err)) {})))
        (or (-> out (json/parse-string true) :value not-empty)
            (throw (ex-info "CI_TOKEN is empty" {}))))))

(def ^:private token-cache (atom nil))

(defn- token []
  (or @token-cache
      (reset! token-cache (fetch-token))))

;;; HTTP

(defn- enc [s]
  (-> (str s)
      (URLEncoder/encode "UTF-8")
      (str/replace "+" "%20")))

(defn- path [& segments]
  (str "/" (str/join "/" (map enc segments))))

(defn- request [method p & {:keys [query body]}]
  (let [resp (http/request
              (cond-> {:method method
                       :uri (str base-url p)
                       :headers {"Authorization" (str "token " (token))
                                 "Accept" "application/json"}
                       :throw false
                       :timeout 60000}
                (seq query) (assoc :query-params query)
                body (-> (assoc :body (json/generate-string body))
                         (assoc-in [:headers "Content-Type"]
                                   "application/json"))))]
    {:status (:status resp)
     :body (:body resp)}))

(defn- truncate [s n tail?]
  (if (> (count s) n)
    (if tail?
      (str "…[truncated " (- (count s) n) " chars]…\n"
           (subs s (- (count s) n)))
      (str (subs s 0 n)
           "\n…[truncated " (- (count s) n) " chars]…"))
    s))

(defn- pretty [body]
  (try (-> body json/parse-string (json/generate-string {:pretty true}))
       (catch Exception _ body)))

(defn- body-text [body {:keys [raw transform]}]
  (cond
    raw (str body)
    transform (-> (str body)
                  (json/parse-string true)
                  transform
                  (json/generate-string {:pretty true}))
    :else (pretty (str body))))

(defn- result [{:keys [status body]} & [{:keys [tail limit] :as opts}]]
  (let [ok? (< status 300)
        text (-> (body-text body (cond-> opts (not ok?) (dissoc :transform)))
                 (truncate (or limit max-chars) tail))]
    {:content [{:type "text"
                :text (if ok? text (str "HTTP " status "\n" text))}]
     :isError (not ok?)}))

;;; Compaction

(def ^:private jobs-page-size 25)

(defn- compact-job [job]
  (select-keys job [:id :key :name :state :project_id :commit_id
                    :subject :author_name :created_at :finished_at]))

(defn- compact-jobs-page [{:keys [jobs total page]}]
  {:page page
   :pages (-> total (+ jobs-page-size -1) (quot jobs-page-size))
   :total total
   :jobs (mapv compact-job jobs)})

(defn- compact-available [job]
  (cond-> (select-keys job [:key :name :runnable :has_instance])
    (seq (:unmet_deps job)) (assoc :unmet_deps (:unmet_deps job))))

(defn- compact-commit-jobs [body]
  (update body :available #(mapv compact-available %)))

(defn- compact-trial [trial]
  (select-keys trial [:id :state :created_at :finished_at]))

(defn- compact-task [task]
  (-> (select-keys task [:id :name :state])
      (assoc :trials (mapv compact-trial (:trials task)))))

(defn- compact-job-detail [state job]
  (-> (select-keys job [:id :key :name :state :commit_id
                        :created_at :finished_at])
      (assoc :task_counts (frequencies (map :state (:tasks job)))
             :tasks (->> (:tasks job)
                         (filter #(or (nil? state) (= state (:state %))))
                         (mapv compact-task)))))

;;; Tools

(def ^:private str-prop {:type "string"})

(def ^:private full-prop
  {:type "boolean"
   :description "Return the unabridged response."})

(defn- schema [required & [optional]]
  {:type "object"
   :properties (merge (zipmap (map name required) (repeat str-prop))
                      optional)
   :required (mapv name required)})

(def job-args [:project :commit :job])

(defn- job-path [{:keys [project commit job]} & more]
  (apply path "projects" project "commits" commit "jobs" job more))

(defn- commit-jobs-path [{:keys [project commit]}]
  (-> (path "projects" project "commits" commit)
      (str "/jobs")))

(defn- http-get [p & {:keys [query] :as opts}]
  (-> (request :get p :query query)
      (result opts)))

(defn- http-post [p & [body]]
  (-> (request :post p :body body)
      result))

(def tools
  [{:name "list_projects"
    :description "List Cider-CI projects."
    :inputSchema (schema [])
    :run (fn [_] (http-get "/projects/"))}

   {:name "get_project"
    :description "A project with its branches."
    :inputSchema (schema [:project])
    :run (fn [{:keys [project]}]
           (http-get (path "projects" project)))}

   {:name "list_jobs"
    :description (str "Recent jobs, 25 per page, newest first; optional"
                      " filters state (e.g. failed) and project (id).")
    :inputSchema (schema [] {"state" str-prop
                             "project" str-prop
                             "page" {:type "integer"}
                             "full" full-prop})
    :run (fn [{:keys [state project page full]}]
           (http-get "/jobs/"
                     :query (cond-> {}
                              state (assoc "state" state)
                              project (assoc "project" project)
                              page (assoc "page" (str page)))
                     :transform (when-not full compact-jobs-page)))}

   {:name "commit_jobs"
    :description (str "Jobs of a commit: created ones and those available"
                      " to create. commit is the full commit id.")
    :inputSchema (schema [:project :commit] {"full" full-prop})
    :run (fn [{:keys [full] :as args}]
           (http-get (commit-jobs-path args)
                     :transform (when-not full compact-commit-jobs)))}

   {:name "get_job"
    :description (str "A job with its tasks (id, name, state, trials) and"
                      " task counts per state; optional filter state"
                      " (e.g. failed).")
    :inputSchema (schema job-args {"state" str-prop "full" full-prop})
    :run (fn [{:keys [state full] :as args}]
           (http-get (job-path args)
                     :transform (when-not full
                                  (partial compact-job-detail state))))}

   {:name "get_task"
    :description "A task with its trials."
    :inputSchema (schema (conj job-args :task))
    :run (fn [args] (http-get (job-path args "tasks" (:task args))))}

   {:name "get_trial"
    :description "A trial with its scripts."
    :inputSchema (schema [:trial])
    :run (fn [{:keys [trial]}] (http-get (path "trials" trial)))}

   {:name "get_script_output"
    :description (str "Output of a trial's script. Returns the tail,"
                      " max_chars long (default 20000).")
    :inputSchema (schema [:trial :script] {"max_chars" {:type "integer"}})
    :run (fn [{:keys [trial script max_chars]}]
           (-> (path "trials" trial "attachments" "scripts" script)
               (http-get :raw true
                         :tail true
                         :limit (or max_chars 20000))))}

   {:name "create_job"
    :description (str "Create (trigger) a job on a commit; key is the job"
                      " key from commit_jobs' available jobs.")
    :inputSchema (schema [:project :commit :key])
    :run (fn [args]
           (http-post (commit-jobs-path args) {:key (:key args)}))}

   {:name "abort_job"
    :description "Abort a job."
    :inputSchema (schema job-args)
    :run (fn [args] (http-post (job-path args "abort")))}

   {:name "retry_job"
    :description "Retry the failed, defective or aborted tasks of a job."
    :inputSchema (schema job-args)
    :run (fn [args] (http-post (job-path args "retry")))}

   {:name "retry_task"
    :description "Retry a failed, defective or aborted task."
    :inputSchema (schema (conj job-args :task))
    :run (fn [args]
           (http-post (job-path args "tasks" (:task args) "retry")))}])

(def tools-by-name (into {} (map (juxt :name identity)) tools))

;;; JSON-RPC

(defn- call-tool [{:keys [name arguments]}]
  (if-let [{:keys [run inputSchema]} (tools-by-name name)]
    (let [args (or arguments {})
          missing (remove #(-> args (get (keyword %)) str not-empty)
                          (:required inputSchema))]
      (if (seq missing)
        {:content [{:type "text"
                    :text (str "Missing arguments: "
                               (str/join ", " missing))}]
         :isError true}
        (try (run args)
             (catch Exception e
               (log "tool error" name (ex-message e))
               {:content [{:type "text" :text (str "Error: " (ex-message e))}]
                :isError true}))))
    (throw (ex-info (str "Unknown tool: " name) {:code -32602}))))

(defn- handle [{:keys [method params]}]
  (case method
    "initialize" {:protocolVersion protocol-version
                  :capabilities {:tools {}}
                  :serverInfo {:name "cider-ci" :version "0.1.0"}}
    "ping" {}
    "tools/list" {:tools (mapv #(dissoc % :run) tools)}
    "tools/call" (call-tool params)
    (throw (ex-info (str "Method not found: " method) {:code -32601}))))

(defn- reply [msg]
  (locking *out*
    (println (json/generate-string msg))
    (flush)))

(defn- process [line]
  (let [{:keys [id method] :as msg}
        (try (json/parse-string line true)
             (catch Exception _
               (reply {:jsonrpc "2.0" :id nil
                       :error {:code -32700 :message "Parse error"}})
               nil))]
    (when (and msg (some? id))
      (reply
       (try {:jsonrpc "2.0" :id id :result (handle msg)}
            (catch Exception e
              {:jsonrpc "2.0" :id id
               :error {:code (or (:code (ex-data e)) -32603)
                       :message (ex-message e)}}))))
    (when (and msg (nil? id) (not (str/starts-with? (str method)
                                                    "notifications/")))
      (log "ignored message without id:" method))))

(defn -main [& _]
  (log "serving" base-url)
  (doseq [line (line-seq (java.io.BufferedReader. *in*))]
    (when-not (str/blank? line)
      (process line))))
