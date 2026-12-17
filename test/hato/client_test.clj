(ns hato.client-test
  (:refer-clojure :exclude [get])
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [hato.client :refer :all]
            [clojure.java.io :as io]
            [hato.middleware :as mw]
            [hato.test-server :as server])
  (:import (java.io InputStream)
           (java.net ProxySelector CookieHandler CookieManager)
           (java.net.http HttpClient$Redirect HttpClient$Version HttpClient)
           (java.time Duration)
           (java.util.concurrent Executors)
           (javax.net.ssl SSLContext SSLParameters)
           (java.util UUID)))

(use-fixtures :once server/with-server)

(deftest test-build-http-client
  (testing "authenticator"
    (is (.isEmpty (.authenticator (build-http-client {}))) "not set by default")
    (is (= "user" (-> (build-http-client {:authenticator {:user "user" :pass "pass"}})
                      .authenticator .get .getPasswordAuthentication .getUserName)))
    (is (.isEmpty (.authenticator (build-http-client {:authenticator :some-invalid-value}))) "ignore invalid input"))

  (testing "connect-timeout"
    (is (.isEmpty (.connectTimeout (build-http-client {}))) "not set by default")
    (is (= 5 (-> (build-http-client {:connect-timeout 5}) (.connectTimeout) ^Duration (.get) (.toMillis))))
    (is (thrown? Exception (build-http-client {:connect-timeout :not-a-number}))))

  (testing "cookie-manager and cookie-policy"
    (is (.isEmpty (.cookieHandler (build-http-client {}))) "not set by default")
    (are [x] (instance? CookieHandler (-> ^HttpClient (build-http-client {:cookie-policy x}) (.cookieHandler) (.get)))
      :none
      :all
      :original-server
      :any-random-thing                              ; Invalid values are ignored, so the default :original-server will be in effect
      )

    (let [cm (CookieManager.)]
      (is (= cm (-> (build-http-client {:cookie-handler cm :cookie-policy :all}) (.cookieHandler) (.get)))
          ":cookie-handler takes precedence over :cookie-policy")))

  (testing "redirect-policy"
    (is (= HttpClient$Redirect/NEVER (.followRedirects (build-http-client {}))) "NEVER by default")
    (are [expected option] (= expected (.followRedirects (build-http-client {:redirect-policy option})))
      HttpClient$Redirect/ALWAYS :always
      HttpClient$Redirect/NEVER :never
      HttpClient$Redirect/NORMAL :normal)
    (is (thrown? Exception (build-http-client {:redirect-policy :not-valid-value}))))

  (testing "priority"
    (is (build-http-client {:priority 1}))
    (is (build-http-client {:priority 256}))
    (is (thrown? Exception (build-http-client {:priority :not-a-number})))
    (are [x] (thrown? Exception (build-http-client {:priority x}))
      :not-a-number
      0
      257))

  (testing "proxy"
    (is (.isEmpty (.proxy (build-http-client {}))) "not set by default")
    (is (.isPresent (.proxy (build-http-client {:proxy :no-proxy}))))
    (is (.isPresent (.proxy (build-http-client {:proxy (ProxySelector/getDefault)})))))

  (testing "executor"
    (let [executor (Executors/newFixedThreadPool 1)
          client (build-http-client {:executor executor})
          stored-executor (.orElse (.executor client) nil)]
      (try
        (is (instance? java.util.concurrent.Executor stored-executor) "executor has proper type")
        (is (= executor stored-executor) "executor set properly")
        (finally
          (.shutdown executor)))))

  (testing "ssl-context"
    (is (= (SSLContext/getDefault) (.sslContext (build-http-client {}))))
    (is (not= (SSLContext/getDefault) (.sslContext (build-http-client {:ssl-context {:keystore         (io/resource "keystore.p12")
                                                                                     :keystore-pass    "borisman"
                                                                                     :trust-store      (io/resource "keystore.p12")
                                                                                     :trust-store-pass "borisman"}})))))

  (testing "ssl-context protocol"
    (is (= "TLS" (.getProtocol ^SSLContext (->SSLContext {}))) "TLS by default")
    (are [protocol] (= protocol (.getProtocol ^SSLContext (->SSLContext {:protocol protocol})))
      "TLSv1.2"
      "TLSv1.3")
    (is (thrown? java.security.NoSuchAlgorithmException (->SSLContext {:protocol "NotAProtocol"}))))

  (testing "ssl-parameters"
    (let [params (doto (SSLParameters.) (.setProtocols (into-array String ["TLSv1.2"])))]
      (is (= ["TLSv1.2"] (vec (.getProtocols (.sslParameters (build-http-client {:ssl-parameters params}))))))))

  (testing "version"
    (is (= HttpClient$Version/HTTP_2 (.version (build-http-client {}))) "HTTP_2 by default")
    (are [expected option] (= expected (.version (build-http-client {:version option})))
      HttpClient$Version/HTTP_1_1 :http-1.1
      HttpClient$Version/HTTP_2 :http-2)
    (is (thrown? Exception (build-http-client {:version :not-valid-value})))))

(deftest test-basic-response
  (testing "basic get request returns response map"
    (let [url (server/http-url "/get")
          r (get url)]
      (is (pos-int? (:request-time r)))
      (is (= 200 (:status r)))
      (is (= url (:uri r)))
      (is (= :http-1.1 (:version r)))
      (is (= :get (-> r :request :request-method)))
      (is (= "gzip, deflate" (get-in r [:request :headers "accept-encoding"])))))

  (testing "setting executor works"
    (let [executor (Executors/newFixedThreadPool 1)]
      (try
        (let [c (build-http-client {:executor executor})
              r (get (server/http-url "/get") {:http-client c})]
          (is (= 200 (:status r))))
        (finally
          (.shutdown executor)))))

  (testing "query encoding"
    (let [r (get (server/http-url "/get?foo=bar<bee"))]
      (is (= (server/http-url "/get?foo=bar%3Cbee") (:uri r)) "encodes illegals"))

    (let [r (get (server/http-url "/get?foo=bar%3Cbee"))]
      (is (= (server/http-url "/get?foo=bar%3Cbee") (:uri r)) "does not double encode")))

  (testing "verbs exist"
    (are [fn] (= 200 (:status (fn (server/http-url "/status/200"))))
      get
      post
      put
      patch
      delete
      head
      options)))

(deftest test-empty-query-string
  ;; hato hands the JDK a URI that keeps the empty query. The JDK HttpClient
  ;; itself omits an empty query from the request line it puts on the wire
  ;; (verified with a raw socket: "GET /foobar HTTP/1.1"), so this cannot be
  ;; observed on the server and is documented in the README instead.
  (testing "hato preserves an empty query string up to the JDK request"
    (is (= "" (:query-string (mw/parse-url "http://example.com/foobar?"))))
    (is (= "http://example.com/foobar?"
           (str (.uri (ring-request->HttpRequest
                       {:scheme :http :server-name "example.com" :uri "/foobar" :query-string ""}))))))
  (testing "no query string stays absent"
    (is (nil? (:query-string (mw/parse-url "http://example.com/foobar"))))
    (is (= "http://example.com/foobar"
           (str (.uri (ring-request->HttpRequest
                       {:scheme :http :server-name "example.com" :uri "/foobar"})))))))

(deftest test-http3-version
  (let [jdk (.feature (Runtime/version))]
    (if (>= jdk 26)
      (testing "maps :http-3 to HTTP_3 on JDK 26+"
        (is (= "HTTP_3" (.name (.version (build-http-client {:version :http-3})))))
        (is (= "HTTP_3" (.name ^HttpClient$Version
                                 (.get (.version (ring-request->HttpRequest
                                                  {:scheme :http :server-name "example.com" :uri "/" :version :http-3}))))))
        (is (thrown? Exception (build-http-client {:version :http-9}))))
      (testing "throws a clear ex-info for :http-3 before JDK 26"
        (doseq [f [#(build-http-client {:version :http-3})
                   #(ring-request->HttpRequest {:scheme :http :server-name "example.com" :uri "/" :version :http-3})]]
          (is (= "HTTP/3 requires JDK 26 or later"
                 (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))))
        (is (thrown? IllegalArgumentException (build-http-client {:version :http-9})))))))

(deftest test-multipart-response
  (testing "basic post request returns response map"
    (let [uuid (.toString (UUID/randomUUID))
          file (java.io.File/createTempFile "hato-" ".test-data")]
      (try
        (spit file uuid)
        (let [r (post (server/http-url "/multipart") {:as        :json
                                                        :multipart [{:name "title" :content "My Awesome Picture"}
                                                                    {:name "Content/type" :content "image/jpeg"}
                                                                    {:name "foo.txt" :part-name "eggplant" :content "Eggplants"}
                                                                    {:name "file" :content file}]})]
          (is (= {:files {:file uuid}
                  :form  {:Content/type "image/jpeg"
                          :eggplant     "Eggplants"
                          :title        "My Awesome Picture"}} (:body r))))
        (finally
          (.delete file))))))

(deftest test-multipart-content-type-header
  (let [parts [{:name "title" :content "My Awesome Picture"}
               {:name "eggplant" :content "Eggplants"}]]
    (testing "a user content-type header keeps the boundary parseable"
      (doseq [h [{"Content-Type" "multipart/form-data"}
                 {"content-type" "multipart/form-data"}
                 {"CONTENT-TYPE" "multipart/form-data; boundary=wrong"}]]
        (let [r (post (server/http-url "/multipart") {:as :json :headers h :multipart parts})]
          (is (= {:eggplant "Eggplants" :title "My Awesome Picture"} (-> r :body :form))
              (str "server parses the body with header " h)))))
    (testing "only one content-type header is sent, with the boundary"
      (let [r (post (server/http-url "/echo") {:as :json :headers {"Content-Type" "multipart/form-data"} :multipart parts})
            ct (get-in r [:body :headers :content-type])]
        (is (re-matches #"multipart/form-data; boundary=hatoBoundary\w+" ct))))
    (testing "keeps a custom multipart subtype"
      (let [r (post (server/http-url "/echo") {:as :json :headers {"Content-Type" "multipart/mixed"} :multipart parts})]
        (is (str/starts-with? (get-in r [:body :headers :content-type]) "multipart/mixed; boundary=hatoBoundary"))))))

(deftest test-multipart-length
  (let [file (java.io.File/createTempFile "hato-" ".test-data")
        _ (spit file "file data")
        echo (fn [parts]
               (:headers (:body (post (server/http-url "/echo") {:as :json :multipart parts}))))]
    (try
      (testing "known-length parts are sent with a content-length"
        (let [h (echo [{:name "s" :content "text"}
                       {:name "b" :content (.getBytes "bytes" "UTF-8")}
                       {:name "f" :content file}
                       {:name "p" :content (.toPath file)}])]
          (is (pos? (Long/parseLong (:content-length h))))
          (is (nil? (:transfer-encoding h)))))
      (testing "an unknown-length part is streamed chunked"
        (let [h (echo [{:name "s" :content "text"}
                       {:name "i" :content (java.io.ByteArrayInputStream. (.getBytes "stream" "UTF-8"))}])]
          (is (nil? (:content-length h)))
          (is (= "chunked" (:transfer-encoding h)))))
      (finally
        (.delete file)))))

(deftest test-basic-response-async
  (testing "basic request returns something"
    (let [r @(request {:url (server/http-url "/get") :async? true})]
      (is (= 200 (:status r)))))

  (testing "basic get request returns response map"
    (let [url (server/http-url "/get")
          r @(get url {:async? true})]
      (is (pos-int? (:request-time r)))
      (is (= 200 (:status r)))
      (is (= url (:uri r)))
      (is (= :http-1.1 (:version r)))
      (is (= :get (-> r :request :request-method)))
      (is (= "gzip, deflate" (get-in r [:request :headers "accept-encoding"])))))

  (testing "callback"
    (is (= 200 @(get (server/http-url "/status/200") {:async? true} :status identity))
        "returns status on success")
    (is (= 400 @(get (server/http-url "/status/400") {:async? true} identity #(-> % ex-data :status)))
        "extracts response map from ex-info on fail")))

(deftest test-async-cancel
  (testing "cancelling the returned future always calls exactly one callback"
    (dotimes [_ 50]
      (let [responded (atom 0)
            raised (promise)
            raised-count (atom 0)
            f (get (server/http-url "/slow")
                   {:async? true}
                   (fn [r] (swap! responded inc) r)
                   (fn [e] (swap! raised-count inc) (deliver raised e)))]
        (.cancel ^java.util.concurrent.Future f true)
        (let [e (deref raised 2000 ::timeout)]
          (is (not= ::timeout e) "raise is called after cancel")
          (Thread/sleep 5)
          (is (zero? @responded) "respond is not called")
          (is (= 1 @raised-count) "raise is called exactly once"))))))

(deftest test-async-cancel-with-retry-handler
  (let [responded (atom 0)
        raised (promise)
        raised-count (atom 0)
        retried (atom 0)
        f (get (server/http-url "/slow")
               {:async? true :retry-handler (fn [_ _ _] (swap! retried inc) true)}
               (fn [r] (swap! responded inc) r)
               (fn [e] (swap! raised-count inc) (deliver raised e)))]
    (.cancel ^java.util.concurrent.Future f true)
    (is (not= ::timeout (deref raised 2000 ::timeout)) "raise is called after cancel")
    (Thread/sleep 50)
    (is (zero? @responded))
    (is (= 1 @raised-count))
    (is (zero? @retried) "a cancelled request is not retried")))

(deftest test-safe-exceptions
  (let [url (str/replace (server/http-url "/status/400") "http://" "http://uname:s3cret@")
        opts {:headers {"Authorization" "Bearer abc" "Cookie" "sid=1" "Proxy-Authorization" "x"
                        "X-Other" "keep"}
              :basic-auth {:user "u" :pass "p"}
              :oauth-token "tok"}
        ex-req (fn [opts*]
                 (try (get url opts*)
                      (catch clojure.lang.ExceptionInfo e (:request (ex-data e)))))
        ex-req-async (fn [opts*]
                       (try @(get url (assoc opts* :async? true))
                            (catch Exception e (:request (ex-data (or (ex-cause e) e))))))
        sensitive? (fn [r]
                     (let [lower (into {} (map (fn [[k v]] [(str/lower-case k) v]) (:headers r)))]
                       (or (contains? lower "authorization") (contains? lower "proxy-authorization")
                           (contains? lower "cookie") (contains? r :basic-auth) (contains? r :oauth-token)
                           (contains? r :user-info) (contains? r :http-request)
                           (str/includes? (str (:url r)) "s3cret"))))]
    (testing "default behavior is unchanged"
      (let [r (ex-req opts)]
        (is (sensitive? r))
        (is (some? (:http-request r)))))
    (testing "safe-exceptions? redacts credentials"
      (doseq [f [ex-req ex-req-async]
              :let [r (f (assoc opts :safe-exceptions? true))]]
        (is (some? r))
        (is (not (sensitive? r)))
        (is (= "keep" (get-in r [:headers "X-Other"])))
        (is (= :get (:request-method r)))))
    (testing "response data is unchanged"
      (try (get url (assoc opts :safe-exceptions? true))
           (catch clojure.lang.ExceptionInfo e
             (is (= 400 (:status (ex-data e))))
             (is (not (str/includes? (str (:uri (ex-data e))) "s3cret"))))))))

(deftest test-exceptions
  (testing "throws on exceptional status"
    (is (thrown? Exception (get (server/http-url "/status/500")))))

  (testing "can opt out"
    (is (= 500 (:status (get (server/http-url "/status/500") {:throw-exceptions false})))))

  (testing "async"
    (is (thrown? Exception @(get (server/http-url "/status/400") {:async? true}))
        "default callbacks throws on error")
    (is (= 400 (:status @(get (server/http-url "/status/400") {:async? true :throw-exceptions false})))
        "default callbacks does not throw if :throw-exceptions is false")))

(deftest test-coercions
  (testing "as default"
    (let [r (get (server/http-url "/get"))]
      (is (string? (:body r)))))

  (testing "as byte array"
    (let [r (get (server/http-url "/get") {:as :byte-array})]
      (is (instance? (Class/forName "[B") (:body r)))
      (is (string? (String. ^bytes (:body r))))))

  (testing "as stream"
    (let [r (get (server/http-url "/get") {:as :stream})]
      (is (instance? InputStream (:body r)))
      (is (string? (-> r :body slurp)))))

  (testing "as string"
    (let [r (get (server/http-url "/get") {:as :string})]
      (is (string? (:body r)))))

  (testing "as auto"
    (let [r (get (server/http-url "/get") {:as :auto})]
      (is (coll? (:body r)))))

  (testing "as json"
    (let [r (get (server/http-url "/get") {:as :json})]
      (is (coll? (:body r)))))

  (testing "large json"
    ; Ensure large json can be parsed without the stream closing prematurely.
    (let [b (:body (get (server/http-url "/large-json") {:as :json}))]
      (is (coll? b))
      (is (= 1000 (count b)))))

  (doseq [content-type ["msgpack" "json"]]
    (testing (str "decode " content-type)
      (let [body {:a [1 2]}
            r (get (server/http-url (str "/transit/" content-type)) {:as :auto})]
        (is (= body (:body r)))))

    (testing (str "empty stream when decoding " content-type)
      (let [r (get (server/http-url (str "/empty-transit/" content-type)) {:as :auto})]
        (is (nil? (:body r)))))))

(deftest test-auth
  (testing "authenticator basic auth (non-preemptive) via client option"
    (let [r (get (server/http-url "/basic-auth/user/pass") {:http-client {:authenticator {:user "user" :pass "pass"}}})]
      (is (= 200 (:status r))))

    (is (thrown? Exception (get (server/http-url "/basic-auth/user/pass") {:http-client {:authenticator {:user "user" :pass "invalid"}}}))))

  (testing "basic auth"
    (let [r (get (server/http-url "/basic-auth/user/pass") {:basic-auth {:user "user" :pass "pass"}})]
      (is (= 200 (:status r))))

    (let [r (get (str/replace (server/http-url "/basic-auth/user/pass") "http://" "http://user:pass@"))]
      (is (= 200 (:status r))))

    (is (thrown? Exception (get (server/http-url "/basic-auth/user/pass") {:basic-auth {:user "user" :pass "invalid"}})))))

(deftest test-redirects
  (let [ssl-context (server/ssl-context-options)
        redirect-to (server/https-url "/get")
        uri (format "%s/redirect-to?url=%s" (server/https-url "") redirect-to)]
    (testing "no redirects (default)"
      (let [r (get uri {:as :string :http-client {:ssl-context ssl-context}})]
        (is (= 302 (:status r)))
        (is (= uri (:uri r)))))

    (testing "explicitly never"
      (let [r (get uri {:as :string :http-client {:redirect-policy :never :ssl-context ssl-context}})]
        (is (= 302 (:status r)))
        (is (= uri (:uri r)))))

    (testing "always redirect"
      (let [r (get uri {:as :string :http-client {:redirect-policy :always :ssl-context ssl-context}})]
        (is (= 200 (:status r)))
        (is (= redirect-to (:uri r)))))

    (testing "normal redirect (same protocol - accepted)"
      (let [r (get uri {:as :string :http-client {:redirect-policy :normal :ssl-context ssl-context}})]
        (is (= 200 (:status r)))
        (is (= redirect-to (:uri r)))))

    (testing "normal redirect (different protocol - denied)"
      (let [https-tp-http-uri (format "%s/redirect-to?url=%s" (server/https-url "") (server/http-url "/get"))
            r (get https-tp-http-uri {:as :string :http-client {:redirect-policy :normal :ssl-context ssl-context}})]
        (is (= 302 (:status r)))
        (is (= https-tp-http-uri (:uri r)))))

    (testing "default max redirects"
      (are [status redirects] (= status (:status (get (server/https-url (str "/redirect/" redirects)) {:http-client {:redirect-policy :normal :ssl-context ssl-context}})))
        200 4
        302 5))))

(deftest test-cookies
  (testing "no cookie manager"
    (let [r (get (server/http-url "/cookies/set/moo/cow") {:as :json :http-client {:redirect-policy :always}})]
      (is (= 200 (:status r)))
      (is (nil? (-> r :body :cookies :moo)))))

  (testing "with cookie manager"
    (let [r (get (server/http-url "/cookies/set/moo/cow") {:as :json :http-client {:redirect-policy :always :cookie-policy :all}})]
      (is (= 200 (:status r)))
      (is (= "cow" (-> r :body :cookies :moo)))))

  (testing "persists over requests"
    (let [c (build-http-client {:redirect-policy :always :cookie-policy :all})
          _ (get (server/http-url "/cookies/set/moo/cow") {:http-client c})
          r (get (server/http-url "/cookies") {:as :json :http-client c})]
      (is (= 200 (:status r)))
      (is (= "cow" (-> r :body :cookies :moo))))))

(deftest test-decompression
  (testing "gzip via byte array"
    (let [r (get (server/http-url "/gzip") {:as :json})]
      (is (= 200 (:status r)))
      (is (true? (-> r :body :gzipped)))))

  (testing "gzip via stream"
    (let [r (get (server/http-url "/gzip") {:as :stream})]
      (is (= 200 (:status r)))
      (is (instance? InputStream (:body r)))))

  (testing "deflate via byte array"
    (let [r (get (server/http-url "/deflate") {:as :json})]
      (is (= 200 (:status r)))
      (is (true? (-> r :body :deflated)))))

  (testing "deflate via stream"
    (let [r (get (server/http-url "/deflate") {:as :stream})]
      (is (= 200 (:status r)))
      (is (instance? InputStream (:body r))))))

(deftest test-http2
  (testing "can make an http2 request"
    (let [r (get (server/h2c-url "/get") {:as :json :http-client {:version :http-2}})]
      (is (= :http-2 (:version r))))))

(deftest custom-middleware
  (let [r (get "" {:middleware [(fn [_client]
                                  (fn [_req]
                                    ::response))]})]
    (is (= ::response r))))

(deftest multi-value-headers
  (testing "We can send and receive multi-value headers"
    (let [response (get (server/http-url "/multi-value") {:headers {"a" "single"
                                                                      "b" ["1" "2"]
                                                                      "c" "1,2"
                                                                      "d" 123}
                                                            :as      :json})]
      (is (= {"content-type" "application/json"
              "foo"          ["bar" "baz"]}
             (select-keys (:headers response) ["foo" "content-type"])))
      (is (= {:a "single" :b ["1" "2"] :c "1,2" :d "123"}
             (:body response))))))

(deftest test-tls-protocol
  (testing "HTTPS requests with an explicit TLS protocol"
    (doseq [protocol ["TLSv1.2" "TLSv1.3"]]
      (let [r (get (server/https-url "/get")
                   {:as :string
                    :http-client {:ssl-context (assoc (server/ssl-context-options) :protocol protocol)}})]
        (is (= 200 (:status r)) protocol))))

  (testing "ssl-parameters pins the negotiated protocol"
    (let [params (doto (SSLParameters.) (.setProtocols (into-array String ["TLSv1.2"])))
          r (get (server/https-url "/get")
                 {:as :string
                  :http-client {:ssl-context (server/ssl-context-options)
                                :ssl-parameters params}})]
      (is (= 200 (:status r)))
      (is (= "TLSv1.2" (-> ^HttpClient (:http-client r) .sslParameters .getProtocols first))))))

(deftest test-retry-handler
  (let [url (fn [kind n] (server/http-url (str "/" kind "/" (UUID/randomUUID) "/" n)))
        io-ex? (fn [ex] (instance? java.io.IOException ex))]
    (testing "no retries by default"
      (is (thrown? java.io.IOException (get (url "flaky" 1) {:as :json}))))

    (testing "sync retry succeeds after N failures, attempts start at 1"
      (let [calls (atom [])
            r (get (url "flaky" 2) {:as :json
                                    :retry-handler (fn [ex attempt req]
                                                     (swap! calls conj [attempt (io-ex? ex) (:request-method req)])
                                                     (io-ex? ex))})]
        (is (= 200 (:status r)))
        (is (= 3 (-> r :body :attempts)))
        (is (= [[1 true :get] [2 true :get]] @calls))))

    (testing "handler returning false stops and rethrows the original exception"
      (let [calls (atom 0)]
        (is (thrown? java.io.IOException
                     (get (url "flaky" 5) {:retry-handler (fn [_ _ _] (swap! calls inc) false)})))
        (is (= 1 @calls))))

    (testing "a handler can retry on HTTP error statuses via the thrown ex-info"
      (let [r (get (url "flaky-status" 2) {:as :json
                                           :retry-handler (fn [ex _ _] (= 503 (:status (ex-data ex))))})]
        (is (= 3 (-> r :body :attempts)))))

    (testing ":auto retries idempotent methods up to 3 attempts in total"
      (is (= 3 (-> (get (url "flaky" 2) {:as :json :retry-handler :auto}) :body :attempts)))
      (let [k (str (UUID/randomUUID))]
        (is (thrown? java.io.IOException
                     (get (server/http-url (str "/flaky/" k "/10")) {:retry-handler :auto})))
        (is (= 3 (-> (get (server/http-url (str "/flaky-hits/" k)) {:as :json}) :body :hits)))))

    (testing ":auto does not retry POST"
      (let [k (str (UUID/randomUUID))]
        (is (thrown? java.io.IOException
                     (post (server/http-url (str "/flaky/" k "/1")) {:body "x" :retry-handler :auto})))
        (is (= 1 (-> (get (server/http-url (str "/flaky-hits/" k)) {:as :json}) :body :hits)))))

    (testing "one-shot InputStream bodies are never retried"
      (let [calls (atom 0)
            k (str (UUID/randomUUID))]
        (is (thrown? java.io.IOException
                     (put (server/http-url (str "/flaky/" k "/1"))
                          {:body (java.io.ByteArrayInputStream. (.getBytes "x"))
                           :retry-handler (fn [_ _ _] (swap! calls inc) true)})))
        (is (= 0 @calls))
        (is (= 1 (-> (get (server/http-url (str "/flaky-hits/" k)) {:as :json}) :body :hits)))))

    (testing "async retry succeeds after N failures and responds exactly once"
      (let [responded (atom 0)
            raised (atom 0)
            calls (atom [])
            f (get (url "flaky" 2) {:as :json
                                    :async? true
                                    :retry-handler (fn [ex attempt _] (swap! calls conj attempt) (io-ex? ex))}
                   (fn [r] (swap! responded inc) r)
                   (fn [_] (swap! raised inc) nil))
            r (deref f 10000 ::timeout)]
        (is (= 3 (-> r :body :attempts)))
        (is (= [1 2] @calls))
        (is (= 1 @responded))
        (is (= 0 @raised))))

    (testing "async final failure raises exactly once"
      (let [responded (atom 0)
            raised (atom [])
            f (get (url "flaky" 5) {:async? true
                                    :retry-handler (fn [_ attempt _] (< attempt 2))}
                   (fn [r] (swap! responded inc) r)
                   (fn [e] (swap! raised conj e) :raised))]
        (is (= :raised (deref f 10000 ::timeout)))
        (is (= 0 @responded))
        (is (= 1 (count @raised)))))

    (testing "async :auto does not retry POST and stops at 3 attempts for GET"
      (let [k (str (UUID/randomUUID))
            raised (promise)]
        (post (server/http-url (str "/flaky/" k "/1")) {:body "x" :async? true :retry-handler :auto} identity #(deliver raised %))
        (is (not= ::timeout (deref raised 10000 ::timeout)))
        (is (= 1 (-> (get (server/http-url (str "/flaky-hits/" k)) {:as :json}) :body :hits))))
      (let [k (str (UUID/randomUUID))
            raised (promise)]
        (get (server/http-url (str "/flaky/" k "/10")) {:async? true :retry-handler :auto} identity #(deliver raised %))
        (is (not= ::timeout (deref raised 10000 ::timeout)))
        (is (= 3 (-> (get (server/http-url (str "/flaky-hits/" k)) {:as :json}) :body :hits)))))))
