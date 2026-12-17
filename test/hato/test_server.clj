(ns hato.test-server
  "Hermetic HTTP endpoints used by hato.client-test."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [org.httpkit.server :as http-kit]
            [ring.middleware.multipart-params :as multipart]
            [ring.util.codec :as codec]
            [ring.util.jakarta.servlet :as servlet])
  (:import (java.io ByteArrayOutputStream File)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.util Base64)
           (java.util.zip DeflaterOutputStream GZIPOutputStream)
           (org.eclipse.jetty.http2.server HTTP2CServerConnectionFactory)
           (org.eclipse.jetty.server ConnectionFactory HttpConfiguration
                                     HttpConnectionFactory Server ServerConnector
                                     SslConnectionFactory SecureRequestCustomizer)
           (org.eclipse.jetty.ee9.servlet ServletContextHandler ServletHolder)
           (org.eclipse.jetty.util.ssl SslContextFactory$Server)))

(def ^:private password "changeit")
(def ^:private servers (atom nil))
(def ^:private flaky-hits (atom {}))

(defn http-url
  "Returns an HTTP URL for a path served by the fixture."
  [path]
  (str (:http-url @servers) path))

(defn http-base-url
  "Returns the HTTP fixture origin."
  []
  (:http-url @servers))

(defn https-url
  "Returns an HTTPS URL for a path served by the fixture."
  [path]
  (str (:https-url @servers) path))

(defn h2c-url
  "Returns an h2c-capable HTTP URL for a path served by the fixture."
  [path]
  (str (:h2c-url @servers) path))

(defn ssl-context-options
  "Returns hato SSL options that trust the fixture's localhost certificate."
  []
  {:trust-store (:keystore @servers)
   :trust-store-pass password})

(defn- json-response
  ([body] (json-response 200 body))
  ([status body]
   {:status status
    :headers {"content-type" "application/json"}
    :body (json/generate-string body)}))

(defn- compressed-response
  [encoding body]
  (let [out (ByteArrayOutputStream.)
        stream (case encoding
                 "gzip" (GZIPOutputStream. out)
                 "deflate" (DeflaterOutputStream. out))]
    (with-open [stream stream]
      (.write stream (.getBytes (json/generate-string body) StandardCharsets/UTF_8)))
    {:status 200
     :headers {"content-type" "application/json"
               "content-encoding" encoding}
     :body (.toByteArray out)}))

(defn- authorization-valid?
  [request user pass]
  (= (str "Basic " (.encodeToString (Base64/getEncoder)
                                      (.getBytes (str user ":" pass) StandardCharsets/UTF_8)))
     (get-in request [:headers "authorization"])))

(defn- cookie-map
  [request]
  (into {}
        (for [cookie (str/split (or (get-in request [:headers "cookie"]) "") #";\s*")
              :when (str/includes? cookie "=")]
          (let [[k v] (str/split cookie #"=" 2)]
            [(keyword k) v]))))

(defn- redirect
  [location]
  {:status 302
   :headers {"location" location}
   :body ""})

(defn- redirect-chain
  [_request count]
  (if (zero? count)
    (json-response {:ok true})
    (redirect (str "/redirect/" (dec count)))))

(defn- multipart-response
  [request]
  (let [params (walk/keywordize-keys (:multipart-params request))]
    (json-response {:files {:file (some-> params :file :tempfile slurp)}
                    :form (select-keys params [:Content/type :eggplant :title])})))

(defn- transit-response
  [type]
  (let [out (ByteArrayOutputStream.)]
    (require 'cognitect.transit)
    ((resolve 'cognitect.transit/write)
     ((resolve 'cognitect.transit/writer) out (keyword type))
     {:a [1 2]})
    {:status 200
     :headers {"content-type" (str "application/transit+" type)}
     :body (.toByteArray out)}))

(defn- hit!
  "Counts a hit for a flaky endpoint key and returns the new count."
  [k]
  (get (swap! flaky-hits update k (fnil inc 0)) k))

(defn- app
  [request]
  (let [uri (:uri request)]
    (when (= uri "/get") (Thread/sleep 5))
    (cond
      (= uri "/get")
      ;; hato reports :request-time in whole milliseconds and a test asserts it
      ;; is positive, which a loopback round trip can miss without a short delay.
      (json-response {:args (codec/form-decode (or (:query-string request) ""))
                      :headers (:headers request)
                      :url (str (name (:scheme request)) "://" (:server-name request)
                                ":" (:server-port request) uri
                                (when-let [query (:query-string request)] (str "?" query)))})

      (re-matches #"/status/\d+" uri)
      {:status (Integer/parseInt (subs uri (count "/status/"))) :headers {} :body ""}

      (re-matches #"/basic-auth/[^/]+/[^/]+" uri)
      (let [[_ user pass] (re-matches #"/basic-auth/([^/]+)/([^/]+)" uri)]
        (if (authorization-valid? request user pass)
          (json-response {:authenticated true :user user})
          {:status 401
           :headers {"www-authenticate" "Basic realm=\"hato-test\""}
           :body ""}))

      (= uri "/redirect-to") (redirect (get (codec/form-decode (:query-string request)) "url"))
      (re-matches #"/redirect/\d+" uri) (redirect-chain request (Integer/parseInt (subs uri (count "/redirect/"))))

      (re-matches #"/cookies/set/[^/]+/[^/]+" uri)
      (let [[_ key value] (re-matches #"/cookies/set/([^/]+)/([^/]+)" uri)]
        {:status 302
         :headers {"set-cookie" (str key "=" value "; Path=/")
                   "location" "/cookies"}
         :body ""})

      (= uri "/cookies") (json-response {:cookies (cookie-map request)})
      (= uri "/gzip") (compressed-response "gzip" {:gzipped true})
      (= uri "/deflate") (compressed-response "deflate" {:deflated true})
      (= uri "/multipart") (multipart-response request)
      (= uri "/echo")
      (json-response {:uri uri
                      :query-string (:query-string request)
                      :headers (:headers request)
                      :content-length (:content-length request)
                      :body (some-> (:body request) slurp)})
      ;; /flaky/<key>/<n> drops the connection without a response for the first n
      ;; hits of <key>, then answers 200 with the hit count.
      (re-matches #"/flaky/[^/]+/\d+" uri)
      (let [[_ k n] (re-matches #"/flaky/([^/]+)/(\d+)" uri)
            hits (hit! k)]
        (if (<= hits (Integer/parseInt n))
          (http-kit/as-channel request {:on-open (fn [ch] (http-kit/close ch))})
          (json-response {:attempts hits})))

      ;; /flaky-status/<key>/<n> answers 503 for the first n hits of <key>, then 200.
      (re-matches #"/flaky-status/[^/]+/\d+" uri)
      (let [[_ k n] (re-matches #"/flaky-status/([^/]+)/(\d+)" uri)
            hits (hit! k)]
        (if (<= hits (Integer/parseInt n))
          {:status 503 :headers {} :body "unavailable"}
          (json-response {:attempts hits})))

      (re-matches #"/flaky-hits/[^/]+" uri)
      (json-response {:hits (get @flaky-hits (second (re-matches #"/flaky-hits/([^/]+)" uri)) 0)})

      (= uri "/slow") (do (Thread/sleep 1500) (json-response {:slow true}))
      (= uri "/large-json") (json-response (take 1000 (repeatedly (constantly {:a 1}))))
      (re-matches #"/transit/(json|msgpack)" uri) (transit-response (second (re-matches #"/transit/(json|msgpack)" uri)))
      (re-matches #"/empty-transit/(json|msgpack)" uri)
      {:status 200
       :headers {"content-type" (str "application/transit+" (second (re-matches #"/empty-transit/(json|msgpack)" uri)))}
       :body nil}
      (= uri "/multi-value")
      {:status 200
       :headers {"foo" ["bar" "baz"]
                 "content-type" "application/json"}
       :body (json/generate-string
              (-> (:headers request)
                  (select-keys ["a" "b" "c" "d"])
                  (update "b" #(str/split % #","))))}
      :else {:status 404 :headers {} :body "not found"})))

(def ^:private handler (multipart/wrap-multipart-params app))

(defn- start-http-server []
  (let [server (http-kit/run-server handler {:port 0 :legacy-return-value? false})]
    {:server server :port (http-kit/server-port server)}))

(defn- servlet-context []
  (doto (ServletContextHandler. ServletContextHandler/NO_SESSIONS)
    (.setContextPath "/")
    (.addServlet (ServletHolder. (servlet/servlet handler)) "/*")))

(defn- start-h2c-server []
  (let [server (Server.)
        configuration (HttpConfiguration.)
        connector (ServerConnector.
                   server
                   (into-array ConnectionFactory
                               [(HttpConnectionFactory. configuration)
                                (HTTP2CServerConnectionFactory. configuration)]))]
    (.setPort connector 0)
    (.addConnector server connector)
    (.setHandler server (servlet-context))
    (.start server)
    {:server server :port (.getLocalPort connector)}))

(defn- generate-keystore []
  (let [dir (Files/createTempDirectory "hato-test-" (make-array java.nio.file.attribute.FileAttribute 0))
        path (.resolve dir "keystore.p12")
        command ["keytool" "-genkeypair" "-noprompt"
                 "-alias" "localhost"
                 "-keystore" (str path)
                 "-storetype" "PKCS12"
                 "-storepass" password
                 "-keypass" password
                 "-dname" "CN=localhost"
                 "-ext" "SAN=dns:localhost,ip:127.0.0.1"
                 "-keyalg" "RSA"
                 "-validity" "2"]]
    (let [process (.start (doto (ProcessBuilder. ^java.util.List command) (.inheritIO)))]
      (when-not (zero? (.waitFor process))
        (Files/deleteIfExists dir)
        (throw (ex-info "Could not generate the test TLS certificate" {:command command}))))
    (.toFile path)))

(defn- start-https-server [^File keystore]
  (let [server (Server.)
        configuration (doto (HttpConfiguration.)
                        (.setSecureScheme "https")
                        (.addCustomizer (SecureRequestCustomizer.)))
        context (doto (SslContextFactory$Server.)
                  (.setKeyStorePath (.getAbsolutePath keystore))
                  (.setKeyStoreType "PKCS12")
                  (.setKeyStorePassword password))
        connector (ServerConnector.
                   server
                   (into-array ConnectionFactory
                               [(SslConnectionFactory. context "http/1.1")
                                (HttpConnectionFactory. configuration)]))]
    (.setPort connector 0)
    (.addConnector server connector)
    (.setHandler server (servlet-context))
    (.start server)
    {:server server :port (.getLocalPort connector)}))

(defn with-server
  "Starts hermetic HTTP/1.1, HTTPS, and h2c listeners for an entire test run."
  [f]
  (let [{http-server :server http-port :port} (start-http-server)
        keystore (generate-keystore)
        {h2c-server :server h2c-port :port} (start-h2c-server)
        {https-server :server https-port :port} (start-https-server keystore)]
    (reset! servers {:http-url (str "http://127.0.0.1:" http-port)
                     :h2c-url (str "http://127.0.0.1:" h2c-port)
                     :https-url (str "https://localhost:" https-port)
                     :keystore keystore})
    (try
      (f)
      (finally
        (http-kit/server-stop! http-server)
        (.stop h2c-server)
        (.stop https-server)
        (Files/deleteIfExists (.toPath keystore))
        (Files/deleteIfExists (.toPath (.getParentFile keystore)))
        (reset! servers nil)))))
