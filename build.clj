(ns build
  "Build and deploy net.clojars.savya/hato with tools.build.

   Usage:
     clojure -T:build jar
     clojure -T:build deploy"
  (:require [clojure.tools.build.api :as b]
            [deps-deploy.deps-deploy :as dd]))

(def lib 'net.clojars.savya/hato)
(def version "1.1.0")
(def class-dir "target/classes")
(def basis (delay (b/create-basis {:project "deps.edn"})))
(def jar-file (format "target/%s-%s.jar" (name lib) version))

(defn clean [_]
  (b/delete {:path "target"})
  (b/delete {:path "pom.xml"}))

(defn jar [_]
  (clean nil)
  (b/write-pom {:class-dir class-dir
                :lib lib
                :version version
                :basis @basis
                :src-dirs ["src"]
                :scm {:url "https://github.com/savyalabs/hato"
                      :connection "scm:git:https://github.com/savyalabs/hato.git"
                      :developerConnection "scm:git:ssh://git@github.com/savyalabs/hato.git"
                      :tag (str "v" version)}
                :pom-data [[:description "An HTTP client for Clojure, wrapping JDK 11's HttpClient."]
                           [:url "https://github.com/savyalabs/hato"]
                           [:licenses
                            [:license
                             [:name "The MIT License"]
                             [:url "https://opensource.org/licenses/MIT"]
                             [:distribution "repo"]]]]})
  (b/copy-dir {:src-dirs ["src"] :target-dir class-dir})
  (b/jar {:class-dir class-dir :jar-file jar-file})
  (println "Wrote" jar-file))

(defn deploy [_]
  (jar nil)
  (dd/deploy {:installer :remote
              :artifact jar-file
              :pom-file (b/pom-path {:lib lib :class-dir class-dir})}))
