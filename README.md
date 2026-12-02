# Java Sentiment Analyzer

Учебный проект: REST API для классификации тональности английского текста, развернутый в Kubernetes с балансировкой, HPA и мониторингом.

## Состав проекта

- `SentimentApp.java` — Java SE 17, наивный байесовский классификатор со сглаживанием Лапласа.
- `Dockerfile` — многостадийная сборка, минимальная JRE (jlink), Alpine.
- `deployment.yaml` — Deployment и Service типа LoadBalancer.
- `ingress.yaml` — маршрут `/api` через Traefik.
- `hpa.yaml` — масштабирование от 3 до 6 реплик при целевом CPU 50% от request.
- `prometheus-values.yaml`, `grafana-values.yaml` — параметры Helm.
- `dashboard.json` — экспорт пяти панелей Grafana.

Модель обучается на небольшом встроенном наборе фраз. Это демонстрационный классификатор, не промышленная NLP-модель. Spring Boot не используется: метрики выдаются вручную в формате Prometheus.

## Сборка и локальная проверка

Требуется Docker. В каталоге исходников:

```bash
docker build -t sentiment-app:1.1 .
docker image inspect sentiment-app:1.1 --format='{{.Size}} bytes'
docker run -d --name sentiment-test -p 8080:8080 sentiment-app:1.1
curl -sG http://localhost:8080/api/sentiment --data-urlencode 'text=hello'
curl -sG http://localhost:8080/api/sentiment --data-urlencode 'text=This is terrible'
curl -sG http://localhost:8080/api/sentiment --data-urlencode 'text=Today is Wednesday'
curl http://localhost:8080/health
curl http://localhost:8080/actuator/prometheus
docker rm -f sentiment-test
```

Ожидаемые ответы классификатора: `positive`, `negative`, `neutral`. Размер собранного в лаборатории образа — 48,1 МБ.

## Kubernetes

Работа выполнена в готовом одновузловом кластере KillerCoda (Kubernetes v1.37.1, containerd). Для повторения нужен рабочий Kubernetes, kubectl, Helm и доступ к образам.

```bash
kubectl get nodes -o wide
kubectl cluster-info
helm version
kubectl create namespace sentiment --dry-run=client -o yaml | kubectl apply -f -
```

Манифест использует `imagePullPolicy: Never`, поэтому образ нужно загрузить в runtime каждого узла. Для одновузловой лаборатории с containerd:

```bash
docker save sentiment-app:1.1 -o sentiment-app.tar
sudo ctr -n k8s.io images import sentiment-app.tar
crictl images | grep sentiment-app
```

Альтернативно для локального Minikube: `minikube image load sentiment-app:1.1`; для Kind: `kind load docker-image sentiment-app:1.1`. Эти варианты в данном проекте не проверялись.

```bash
kubectl apply -f deployment.yaml
kubectl rollout status deployment/sentiment-app -n sentiment
kubectl get pods,svc -n sentiment
kubectl get endpointslices -n sentiment
```

## Ingress

Команда соответствует схеме Helm-чарта Traefik, использованной в лаборатории. При другой версии чарта проверьте `helm show values traefik/traefik`.

```bash
helm repo add traefik https://traefik.github.io/charts
helm repo update
helm upgrade --install traefik traefik/traefik \
  --namespace traefik --create-namespace \
  --set service.spec.type=NodePort \
  --set ports.web.nodePort=30081 \
  --set providers.kubernetesIngress.enabled=true \
  --set ingressClass.enabled=true
kubectl rollout status deployment/traefik -n traefik
kubectl apply -f ingress.yaml
NODE_IP=$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')
curl -i "http://${NODE_IP}:30081/api/sentiment?text=hello"
```

В KillerCoda внешний IP LoadBalancer остался pending. Прямой доступ через NodePort 30080 и Ingress через 30081 проверены. Для локального Minikube можно также использовать `minikube tunnel` для выделения адреса LoadBalancer.

Проверка балансировки:

```bash
for i in $(seq 1 15); do
  curl -s -D - -o /dev/null "http://${NODE_IP}:30080/api/sentiment?text=hello" | grep -i X-Pod-Name
done
```

## HPA

Установите Metrics Server, если Metrics API отсутствует. Для лабораторного кластера с недоверенным сертификатом kubelet может потребоваться `--kubelet-insecure-tls`; это допустимо только в изолированной тестовой среде. В рабочем кластере следует настроить доверенные сертификаты.

```bash
kubectl apply -f https://github.com/kubernetes-sigs/metrics-server/releases/latest/download/components.yaml
kubectl rollout status deployment/metrics-server -n kube-system
kubectl top nodes
kubectl top pods -n sentiment
kubectl apply -f hpa.yaml
kubectl get hpa -n sentiment
```

Если Metrics Server не получает метрики, сначала проверьте его логи и настройки сертификатов. Для теста нагрузки можно создать временный pod (только в собственной лаборатории):

```bash
kubectl run load-generator -n sentiment --image=busybox:1.37 --restart=Never -- /bin/sh -c 'while true; do wget -q -O /dev/null http://sentiment-service/api/sentiment?text=hello; done'
kubectl get hpa,pods -n sentiment -w
```

После теста удалите генератор: `kubectl delete pod load-generator -n sentiment`. В исходном эксперименте HPA увеличил число реплик с 3 до 6, затем вернул к 3. Повторный тест может дать иной результат в зависимости от мощности узла и нагрузки.

## Prometheus и Grafana

```bash
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm repo add grafana-community https://grafana-community.github.io/helm-charts
helm repo update
kubectl create namespace monitoring --dry-run=client -o yaml | kubectl apply -f -
helm upgrade --install prometheus prometheus-community/prometheus -n monitoring -f prometheus-values.yaml
helm upgrade --install grafana grafana-community/grafana -n monitoring -f grafana-values.yaml
kubectl rollout status deployment/grafana -n monitoring
kubectl get pods,svc,pvc -n monitoring
kubectl get secret -n monitoring grafana -o jsonpath='{.data.admin-password}' | base64 --decode; echo
kubectl port-forward svc/grafana 3000:80 -n monitoring
```

Откройте http://localhost:3000, логин `admin`. В KillerCoda используйте `--address 0.0.0.0` и меню Traffic / Ports только в рамках временной лаборатории. Не публикуйте пароль.

Источник Prometheus: `http://prometheus-server.monitoring.svc.cluster.local`. Проверьте подключение в Connections → Data sources. Импортируйте `dashboard.json` через Dashboards → Import. При несовпадении UID источника данных выберите свой Prometheus или замените UID в JSON.

| Панель | PromQL |
|---|---|
| Total Requests | `sum(sentiment_requests_total)` |
| Requests per Second | `sum(rate(sentiment_requests_total[5m]))` |
| Sentiment Distribution | `sum by (sentiment) (increase(sentiment_predictions_total[5m]))` |
| JVM Heap Usage (%) | `100 * jvm_heap_used_bytes / jvm_heap_max_bytes` |
| Available Replicas | `count(jvm_heap_used_bytes)` |

Total Requests — сумма счетчиков наблюдаемых экземпляров, не долговременный итог. Available Replicas — число наблюдаемых рядов метрики, а не статус готовности Deployment. В лаборатории постоянное хранение Prometheus отключено, срок хранения 2 часа; Grafana использует PVC 1 GiB.

## Результаты и ограничения

- HTTP API работает; все три категории проверены.
- Образ меньше 150 МБ; три реплики и масштабирование до шести подтверждены.
- Запрос через Ingress возвращает HTTP 200.
- Grafana отображает пять панелей; экспорт JSON сохранен.
- Один узел, ограниченный CPU, нет выделенного внешнего IP, нет независимого тестового датасета.
- При переносе в production необходимы TLS, аутентификация API, безопасное хранение секретов, тесты качества модели и многоузловая конфигурация.
