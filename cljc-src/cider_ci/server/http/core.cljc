(ns cider-ci.server.http.core)

(def HTTP_UNSAFE_METHODS #{:delete :patch :post :put})
(def HTTP_SAFE_METHODS #{:get :head :options :trace})
