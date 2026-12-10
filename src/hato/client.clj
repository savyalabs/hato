(ns hato.client
  "Core implementation of an HTTP client wrapping JDK11's java.net.http.HttpClient."
  (:refer-clojure :exclude [get])
  (:require
   [clojure.string :as str]
   [hato.middleware :as middleware]
   [clojure.java.io :as io])
  (:import
   (java.net.http
    HttpClient$Redirect
    HttpClient$Version
    HttpResponse$BodyHandlers
    HttpRequest$BodyPublisher
    HttpRequest$BodyPublishers HttpResponse HttpClient HttpRequest HttpClient$Builder HttpRequest$Builder)
   (java.net CookiePolicy CookieManager URI ProxySelector Authenticator PasswordAuthentication CookieHandler)
   (javax.net.ssl KeyManagerFactory TrustManagerFactory SSLContext X509TrustManager TrustManager)
   (java.security KeyStore SecureRandom)
   (java.time Duration)
   (java.util.concurrent CompletableFuture CompletionException ExecutionException CancellationException)
   (java.util.function BiConsumer Function Supplier)
   (java.io File InputStream IOException)
   (clojure.lang ExceptionInfo)
   (java.security.cert X509Certificate)))

(set! *warn-on-reflection* true)

(defn- ->Authenticator
  [v]
  (if (instance? Authenticator v)
    v
    (let [{:keys [user pass]} v]
      (when (and user pass)
        (proxy [Authenticator] []
          (getPasswordAuthentication []
            (PasswordAuthentication. user (char-array pass))))))))

(defn- ->BodyPublisher
  "Returns a BodyPublisher.

  If not provided a BodyPublisher explicitly, tries to create one
  based on the request.

  Defaults to a string publisher if nothing matches.

  https://docs.oracle.com/en/java/javase/11/docs/api/java.net.http/java/net/http/HttpRequest.BodyPublisher.html"
  [{:keys [body]}]
  (if (instance? HttpRequest$BodyPublisher body)
    body
    (cond
      (nil? body) (HttpRequest$BodyPublishers/noBody)
      (bytes? body) (HttpRequest$BodyPublishers/ofByteArray body)
      (instance? File body) (HttpRequest$BodyPublishers/ofFile (.toPath ^File body))
      (instance? InputStream body) (HttpRequest$BodyPublishers/ofInputStream (reify Supplier
                                                                               (get [_]
                                                                                 body)))
      :else (HttpRequest$BodyPublishers/ofString body))))

(defn- ->ProxySelector
  "Returns a ProxySelector.

  `v` should be :no-proxy, to always return Proxy.NO_PROXY, or an instance of a ProxySelector.
  If not, returns the system default ProxySelector silently.

  https://docs.oracle.com/en/java/javase/11/docs/api/java.base/java/net/ProxySelector.html"
  [v]
  (cond
    (instance? ProxySelector v) v
    (= :no-proxy v) HttpClient$Builder/NO_PROXY
    :else (ProxySelector/getDefault)))

(defn- ->Redirect
  "Returns a HttpClient$Redirect.

  `v` should be a keyword corresponding to a Redirect, or a Redirect itself.

  https://docs.oracle.com/en/java/javase/11/docs/api/java.net.http/java/net/http/HttpClient.Redirect.html"
  [v]
  (if (instance? HttpClient$Redirect v)
    v
    (-> v name str/upper-case HttpClient$Redirect/valueOf)))

(defn- load-keystore
  ^KeyStore [store store-type store-pass]
  (when store
    (with-open [kss (io/input-stream store)]
      (doto (KeyStore/getInstance store-type)
        (.load kss (char-array store-pass))))))

(def insecure-tm (reify X509TrustManager
                   (checkClientTrusted [_ _ _])
                   (checkServerTrusted [_ _ _])
                   (getAcceptedIssuers [_] (into-array X509Certificate []))))

(defn ->SSLContext
  "Returns an SSLContext.

  `v` should be an SSLContext, or a map with the following keys:

  `keystore` is an URL e.g. (io/resource somepath.p12)
  `keystore-pass` is the password for the keystore
  `keystore-type` is the type of keystore to create [note: not the type of the file] (default: pkcs12)
  `trust-store` is an URL e.g. (io/resource cacerts.p12)
  `trust-store-pass` is the password for the trust store
  `trust-store-type` is the type of trust store to create [note: not the type of the file] (default: pkcs12)
  `insecure?` if true, an insecure trust manager accepting all server certificates will be configured.
  `protocol` the protocol name passed to `SSLContext/getInstance` (default: TLS). This selects the context
  implementation and does not by itself forbid other protocol versions; use `ssl-parameters` on the client
  or the `jdk.tls.client.protocols` system property to restrict the versions that may be negotiated.

  If either `keystore` or `trust-store` are not provided, the respective default will be used, which can be overridden
  by java options `-Djavax.net.ssl.keyStore` and `-Djavax.net.ssl.trustStore`, respectively."
  [v]
  (if (instance? SSLContext v)
    v
    (let [{:keys [keystore keystore-type keystore-pass trust-store trust-store-type trust-store-pass insecure? protocol]
           :or   {keystore-type "pkcs12" trust-store-type "pkcs12" protocol "TLS"}} v

          key-managers (when-let [ks (load-keystore keystore keystore-type keystore-pass)]
                         (.getKeyManagers (doto (KeyManagerFactory/getInstance (KeyManagerFactory/getDefaultAlgorithm))
                                            (.init ks (char-array keystore-pass)))))

          trust-managers (if insecure?
                           (into-array TrustManager [insecure-tm])
                           (when-let [ts (load-keystore trust-store trust-store-type trust-store-pass)]
                             (.getTrustManagers (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm))
                                                  (.init ts)))))]

      (doto (SSLContext/getInstance ^String protocol)
        (.init key-managers
               trust-managers
               (SecureRandom.))))))

(defn- ->Version
  "Returns a HttpClient$Version.

  `v` should be a keyword corresponding to a Version, or a Version itself
  e.g. :http-1.1 -> HTTP_1_1, :http-2 -> HTTP_2

  https://docs.oracle.com/en/java/javase/11/docs/api/java.net.http/java/net/http/HttpClient.Version.html"
  [v]
  (if (instance? HttpClient$Version v)
    v
    (let [enum-name (-> v name str/upper-case (str/replace #"[-\.]" "_"))]
      (try
        (HttpClient$Version/valueOf enum-name)
        (catch IllegalArgumentException e
          ;; HTTP_3 only exists on JDK 26+, so it is resolved by name, never statically.
          (if (= "HTTP_3" enum-name)
            (throw (ex-info "HTTP/3 requires JDK 26 or later" {:version v :jdk (str (Runtime/version))} e))
            (throw e)))))))

(defn- Version->kw
  "Turns string value of an HttpClient$Version into a keyword.
  e.g. HTTP_1_1 -> :http-1.1"
  [s]
  (-> s (str/replace #"^HTTP_(.+)$" "http-$1") (str/replace "_" ".") keyword))

(defn- response-map
  "Creates a response map.
  This will then be passed back through the middleware before being returned to the client.

  `request` is the map of request options output by `make-request`
  `response` is the raw HttpResponse"
  [{:keys [request ^HttpResponse response http-client]}]
  {:uri         (str (.uri response))
   :status      (.statusCode response)
   :body        (.body response)
   :headers     (->> (.map (.headers response))
                     (map (fn [[k v]] (if (> (count v) 1) [k v] [k (first v)])))
                     (into {}))
   :version     (-> response .version .name Version->kw)
   :http-client http-client
   :request     (assoc request :http-request (.request response))})

(def cookie-policies
  {:none            CookiePolicy/ACCEPT_NONE
   :all             CookiePolicy/ACCEPT_ALL
   :original-server CookiePolicy/ACCEPT_ORIGINAL_SERVER})

(defn- cookie-manager
  "Creates a CookieManager.

  `cookie-policy` maps to a CookiePolicy, accepting :all, :none, :original-server (default), or a CookiePolicy implementation.

  Invalid values will result in a CookieManager with the default policy (original server).

  https://docs.oracle.com/en/java/javase/11/docs/api/java.base/java/net/CookieManager.html"
  [cookie-policy]
  (when cookie-policy
    (let [cm (CookieManager.)]
      (if (instance? CookiePolicy cookie-policy)
        (doto cm (.setCookiePolicy cookie-policy))

        (if-let [cp (cookie-policies cookie-policy)]
          (doto cm (.setCookiePolicy cp))
          cm)))))

;;;

(defn- with-headers
  ^HttpRequest$Builder [builder headers]
  (reduce-kv
   (fn [^HttpRequest$Builder b ^String hk hv]
     (if (sequential? hv)
       (reduce
        (fn [^HttpRequest$Builder acc-b shv]
          (.header acc-b hk (str shv)))
        b
        hv)
       (.header b hk (str hv))))
   builder
   headers))

(defn- with-authenticator
  ^HttpClient$Builder [^HttpClient$Builder b a]
  (if-some [a (->Authenticator a)]
    (.authenticator b a)
    b))

(defn- with-cookie-handler
  ^HttpClient$Builder [^HttpClient$Builder b cookie-handler cookie-policy]
  (if-some [^CookieHandler ch (or cookie-handler (cookie-manager cookie-policy))]
    (.cookieHandler b ch)
    b))

(defn ^HttpClient build-http-client
  "Creates an HttpClient from an option map.

  Options:
  `authenticator` a java.net.Authenticator or {:user \"user\" :pass \"pass\"}
  `cookie-handler` a java.net.CookieHandler
  `cookie-policy` :none, :all, :original-server. cookie-handler takes precedence if specified
  `connect-timeout` in milliseconds
  `executor` a java.util.concurrent.Executor
  `redirect-policy` :never (default), :normal, :always
  `priority` an integer between 1 and 256 inclusive for HTTP/2 requests
  `proxy` a java.net.ProxySelector or :no-proxy
  `ssl-context` an javax.net.ssl.SSLContext
  `ssl-parameters a javax.net.ssl.SSLParameters
  `version` :http-1.1 :http-2 :http-3 (JDK 26 or later)"
  [{:keys [authenticator
           cookie-handler
           cookie-policy
           connect-timeout
           executor
           redirect-policy
           priority
           proxy
           ssl-context
           ssl-parameters
           version]}]
  (cond-> (HttpClient/newBuilder)
    connect-timeout (.connectTimeout (Duration/ofMillis connect-timeout))
    executor (.executor executor)
    redirect-policy (.followRedirects (->Redirect redirect-policy))
    priority (.priority priority)
    proxy (.proxy (->ProxySelector proxy))
    version (.version (->Version version))
    ssl-context (.sslContext (->SSLContext ssl-context))
    ssl-parameters (.sslParameters ssl-parameters)
    authenticator (with-authenticator authenticator)
    (or cookie-handler cookie-policy) (with-cookie-handler cookie-handler cookie-policy)
    true .build))

(defn ^HttpRequest ring-request->HttpRequest
  "Creates an HttpRequest from a ring request map.

  -- Standard ring request
  Aside from headers, these will be generated via middleware by simply passing a single :url option.

  `scheme` The transport protocol, :http or :https
  `server-name` hostname e.g. google.com
  `uri` The resource excluding query string and '?', starting with '/'.
  `server-port` Integer
  `query-string` Query string, if present
  `request-method` Lowercase keyword corresponding to a HTTP request method, such as :get or :post.
  `headers` Map of lower case strings to header values, concatenated with ',' when multiple values for a key.

  -- Options specific to HttpRequest
  `expect-continue` boolean (default false)
  `timeout` in milliseconds
  `version` :http-1.1 :http-2 :http-3 (JDK 26 or later)"
  [{:keys [scheme
           server-name
           uri
           server-port
           query-string
           headers
           request-method
           timeout
           version
           expect-continue]
    :or   {request-method :get}
    :as   req}]
  (cond-> (HttpRequest/newBuilder
           (URI. (str (name scheme)
                      "://"
                      server-name
                      (some->> server-port (str ":"))
                      uri
                      (some->> query-string (str "?")))))
    expect-continue (.expectContinue expect-continue)
    version (.version (->Version version))
    headers (with-headers headers)
    timeout (.timeout (Duration/ofMillis timeout))
    true (-> (.method (str/upper-case (name request-method))
                      (->BodyPublisher req))
             .build)))

(defn- unwrap-async-exception
  "Unwraps CompletionException and ExecutionException to the root cause, such as an IOException."
  [^Throwable ex]
  (if (or (instance? CompletionException ex) (instance? ExecutionException ex))
    (if-let [cause (.getCause ex)]
      (recur cause)
      ex)
    ex))

(defn request*
  [{:keys [http-client async?]
    :as   req} & [respond raise]]
  (let [^HttpClient http-client (if (instance? HttpClient http-client) http-client (build-http-client http-client))
        http-request (ring-request->HttpRequest req)
        bh (HttpResponse$BodyHandlers/ofInputStream)]
    (if-not async?
      (let [resp (.send http-client http-request bh)]
        (response-map
         {:request     req
          :http-client http-client
          :response    resp}))

      (let [root (.sendAsync http-client http-request bh)
            chained (-> root
                        (.thenApply
                         (reify Function
                           (apply [_ resp]
                             (respond
                              (response-map
                               {:request     req
                                :http-client http-client
                                :response    resp})))))
                        (.exceptionally
                         (reify Function
                           (apply [_ e]
                             (let [cause (.getCause ^Exception e)]
                               (if (instance? ExceptionInfo cause)
                                 (raise cause)
                                 (raise e)))))))
            ;; Cancelling a derived stage completes it before the handlers run, so
            ;; the returned future forwards cancel to the root request instead.
            result (proxy [CompletableFuture] []
                     (cancel [interrupt?]
                       (.cancel root interrupt?)))]
        (.whenComplete ^CompletableFuture chained
                       (reify BiConsumer
                         (accept [_ v e]
                           (if e
                             (.completeExceptionally ^CompletableFuture result e)
                             (.complete ^CompletableFuture result v)))))
        result))))

(def ^:private idempotent-methods #{:get :head :options :put :delete :trace})

(def ^:private max-auto-attempts 3)

(defn- auto-retry-handler
  "The `:auto` retry handler: retries idempotent methods on an IOException,
  up to `max-auto-attempts` attempts in total."
  [ex attempt req]
  (and (instance? IOException ex)
       (< attempt max-auto-attempts)
       (contains? idempotent-methods (:request-method req :get))))

(defn- ->retry-handler
  [v]
  (cond
    (= :auto v) auto-retry-handler
    (ifn? v) v
    :else (throw (ex-info "`:retry-handler` must be a function or :auto" {:retry-handler v}))))

(defn- retryable-request?
  "One-shot streams cannot be replayed, so such requests are never retried."
  [{:keys [body]}]
  (not (instance? InputStream body)))

(defn- retry-sync
  [wrapped req handler]
  (loop [attempt 1]
    (let [outcome (try
                    {:resp (wrapped req)}
                    (catch InterruptedException e (throw e))
                    (catch Exception e {:ex e}))]
      (if-let [ex (:ex outcome)]
        (if (and (retryable-request? req) (handler ex attempt req))
          (recur (inc attempt))
          (throw ex))
        (:resp outcome)))))

(defn- retry-async
  "Runs `wrapped` asynchronously, retrying through `handler`. Nothing blocks:
  every retry is chained from the completion of the previous attempt.
  `respond` or `raise` is called exactly once, with the final outcome."
  [wrapped req handler respond raise]
  (let [current (atom nil)
        cancelled? (atom false)
        ^CompletableFuture result (proxy [CompletableFuture] []
                                    (cancel [interrupt?]
                                      (reset! cancelled? true)
                                      (when-let [^CompletableFuture f @current]
                                        (.cancel f interrupt?))
                                      (let [^CompletableFuture me this]
                                        (.completeExceptionally me (CancellationException.)))))
        finish-ok (fn [resp]
                    (try
                      (.complete result (respond resp))
                      (catch Throwable t
                        (.completeExceptionally result t))))
        finish-err (fn [e]
                     (try
                       (.complete result (raise e))
                       (catch Throwable t
                         (.completeExceptionally result t))))]
    (letfn [(attempt-request [attempt]
              (try
                (reset! current
                        (wrapped req
                                 finish-ok
                                 (fn [e] (on-error attempt e))))
                (catch Throwable t
                  (finish-err t))))
            (on-error [attempt e]
              (let [cause (unwrap-async-exception e)
                    retry? (try
                             (and (not @cancelled?)
                                  (retryable-request? req)
                                  (handler cause attempt req))
                             (catch Throwable t
                               (finish-err t)
                               ::handler-failed))]
                (cond
                  (= ::handler-failed retry?) nil
                  retry? (attempt-request (inc attempt))
                  :else (finish-err e))))]
      (attempt-request 1))
    result))

(defn request
  [req & [respond raise]]
  (let [middleware (or (:middleware req) middleware/default-middleware)
        wrapped (middleware/wrap-request request* middleware)
        retry-handler (some-> (:retry-handler req) ->retry-handler)]
    (cond
      (and (:async? req) retry-handler)
      (retry-async wrapped req retry-handler (or respond identity) (or raise #(throw %)))

      (:async? req)
      (wrapped req (or respond identity) (or raise #(throw %)))

      retry-handler
      (retry-sync wrapped req retry-handler)

      :else
      (wrapped req))))

(defn- configure-and-execute
  "Convenience wrapper"
  [method url & [opts respond raise]]
  (request (merge opts {:request-method method :url url}) respond raise))

(def
  ^{:arglists '([url & {:keys [accept accept-encoding content-type body as coerce query-params form-params multi-param-style multipart headers basic-auth oauth-token decompress-body? throw-exceptions? async? http-client expect-continue timeout version] :as opts}])
    :doc "Makes an HTTP GET request."}
  get
  (partial configure-and-execute :get))

(def
  ^{:arglists '([url & {:keys [accept accept-encoding content-type body as coerce query-params form-params multi-param-style multipart headers basic-auth oauth-token decompress-body? throw-exceptions? async? http-client expect-continue timeout version] :as opts}])
    :doc "Makes an HTTP POST request."}
  post
  (partial configure-and-execute :post))

(def
  ^{:arglists '([url & {:keys [accept accept-encoding content-type body as coerce query-params form-params multi-param-style multipart headers basic-auth oauth-token decompress-body? throw-exceptions? async? http-client expect-continue timeout version] :as opts}])
    :doc "Makes an HTTP PUT request."}
  put
  (partial configure-and-execute :put))

(def
  ^{:arglists '([url & {:keys [accept accept-encoding content-type body as coerce query-params form-params multi-param-style multipart headers basic-auth oauth-token decompress-body? throw-exceptions? async? http-client expect-continue timeout version] :as opts}])
    :doc "Makes an HTTP PATCH request."}
  patch
  (partial configure-and-execute :patch))

(def
  ^{:arglists '([url & {:keys [accept accept-encoding content-type body as coerce query-params form-params multi-param-style multipart headers basic-auth oauth-token decompress-body? throw-exceptions? async? http-client expect-continue timeout version] :as opts}])
    :doc "Makes an HTTP DELETE request."}
  delete
  (partial configure-and-execute :delete))

(def
  ^{:arglists '([url & {:keys [accept accept-encoding content-type body as coerce query-params form-params multi-param-style multipart headers basic-auth oauth-token decompress-body? throw-exceptions? async? http-client expect-continue timeout version] :as opts}])
    :doc "Makes an HTTP HEAD request."}
  head
  (partial configure-and-execute :head))

(def
  ^{:arglists '([url & {:keys [accept accept-encoding content-type body as coerce query-params form-params multi-param-style multipart headers basic-auth oauth-token decompress-body? throw-exceptions? async? http-client expect-continue timeout version] :as opts}])
    :doc "Makes an HTTP OPTIONS request."}
  options
  (partial configure-and-execute :options))
