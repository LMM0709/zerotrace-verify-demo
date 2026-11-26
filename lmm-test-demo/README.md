# lmm-test-demo 编译部署运行指南

## 概述

lmm-test-demo 是一个 gRPC 微服务示例项目，包含三个服务：
- **user-service**: 用户服务 (端口 8081)
- **order-service**: 订单服务 (端口 8082)
- **web-service**: Web 前端服务 (端口 8080)

## 快速开始

### 一键编译部署

```bash
cd /tmp/zerotrace-verify-demo/lmm-test-demo
./build-and-deploy.sh
```

脚本执行流程：
1. 编译 Java 项目 (maven)
2. 修复 docker-entrypoint.sh
3. 构建 Docker 镜像
4. 验证镜像内容
5. 导出镜像为 tar 包
6. 创建 image-loader Pod 导入镜像到 containerd
7. 清理旧 Pods
8. 部署到 Kubernetes
9. 等待 Pods 就绪

---

## 手动部署步骤

### 1. 编译 Java 项目

```bash
cd /tmp/zerotrace-verify-demo/lmm-test-demo

# 编译各服务
cd user-service && mvn clean package -DskipTests -q
cd ../order-service && mvn clean package -DskipTests -q
cd ../web-service && mvn clean package -DskipTests -q
```

### 2. 构建 Docker 镜像

```bash
# 修复 docker-entrypoint.sh
for service in user-service order-service web-service; do
    echo "#!/bin/sh" > "$service/docker-entrypoint.sh"
    echo "exec java -jar /home/$service.jar" >> "$service/docker-entrypoint.sh"
done

# 构建镜像
cd user-service && docker build --network=host --no-cache -t user-service:1.0 .
cd ../order-service && docker build --network=host --no-cache -t order-service:1.0 .
cd ../web-service && docker build --network=host --no-cache -t web-service:1.0 .
```

### 3. 导出并导入镜像到 Kubernetes

```bash
cd /tmp

# 导出镜像
docker save user-service:1.0 -o user-service.tar
docker save order-service:1.0 -o order-service.tar
docker save web-service:1.0 -o web-service.tar

# 创建 image-loader Pod
cat > /tmp/image-loader.yaml << 'EOF'
apiVersion: v1
kind: Pod
metadata:
  name: image-loader
  namespace: lmm-test-demo
spec:
  hostPID: true
  containers:
  - name: loader
    image: registry.cn-beijing.aliyuncs.com/deepflow-demo/opentelemetry-javaagent:1.15.0
    imagePullPolicy: IfNotPresent
    command: ["sh", "-c", "sleep 3600"]
    securityContext:
      privileged: true
    volumeMounts:
    - name: tar-files
      mountPath: /tar
    - name: containerd-sock
      mountPath: /run/containerd
    - name: usr-bin
      mountPath: /host-usr-bin
    - name: lib64
      mountPath: /lib64
  volumes:
  - name: tar-files
    hostPath:
      path: /tmp
  - name: containerd-sock
    hostPath:
      path: /run/containerd
  - name: usr-bin
    hostPath:
      path: /usr/bin
  - name: lib64
    hostPath:
      path: /lib64
EOF

kubectl apply -f /tmp/image-loader.yaml

# 等待 Pod 就绪
kubectl wait --for=condition=ready pod/image-loader -n lmm-test-demo --timeout=60s

# 导入镜像
kubectl exec image-loader -n lmm-test-demo -- sh -c "/host-usr-bin/ctr -n k8s.io images import /tar/user-service.tar"
kubectl exec image-loader -n lmm-test-demo -- sh -c "/host-usr-bin/ctr -n k8s.io images import /tar/order-service.tar"
kubectl exec image-loader -n lmm-test-demo -- sh -c "/host-usr-bin/ctr -n k8s.io images import /tar/web-service.tar"

# 删除 image-loader
kubectl delete -f /tmp/image-loader.yaml --force
```

### 4. 部署到 Kubernetes

```bash
kubectl apply -f /tmp/zerotrace-verify-demo/lmm-test-demo/k8s.yaml
```

### 5. 验证部署状态

```bash
# 查看 Pod 状态
kubectl get pods -n lmm-test-demo

# 查看 Service
kubectl get svc -n lmm-test-demo

# 等待 Pods 就绪
kubectl wait --for=condition=ready pod -l app=user-service -n lmm-test-demo --timeout=120s
kubectl wait --for=condition=ready pod -l app=order-service -n lmm-test-demo --timeout=120s
kubectl wait --for=condition=ready pod -l app=web-service -n lmm-test-demo --timeout=120s
```

---

## 服务访问

获取节点信息：
```bash
NODE_IP=$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')
NODE_PORT=$(kubectl get svc web-service -n lmm-test-demo -o jsonpath='{.spec.ports[0].nodePort}')
```

| 服务 | 类型 | 访问地址 |
|------|------|----------|
| **user-service** | ClusterIP | `http://user-service:8081` (集群内) |
| **order-service** | ClusterIP | `http://order-service:8082` (集群内) |
| **web-service** | NodePort | `http://<NODE_IP>:<NODE_PORT>` |

### API 调用示例

```bash
# 集群内调用 user 服务
curl http://user-service:8081/api/userquery/user

# 集群内调用 order 服务
curl http://order-service:8082/api/orderquery/order

# 外部调用 web 服务
curl http://$NODE_IP:$NODE_PORT/api/webquery/orderTwo
```

**预期返回**:
```json
{"user":{"id":"1","name":"tester"},"order":{"orderId":"1","orderName":"smile"},"name":"tester"}
```

---

## 清理

```bash
# 删除所有资源
kubectl delete -f /tmp/zerotrace-verify-demo/lmm-test-demo/k8s.yaml

# 删除镜像 (可选)
docker rmi user-service:1.0 order-service:1.0 web-service:1.0
rm -f /tmp/*.tar
```

---

## K8s 资源结构

```
lmm-test-demo namespace
├── Deployment/user-service    (replicas: 1)
├── Service/user-service       (ClusterIP: 8081)
├── Deployment/order-service   (replicas: 1)
├── Service/order-service      (ClusterIP: 8082)
├── Deployment/web-service     (replicas: 1)
└── Service/web-service        (NodePort: 8080:<PORT>)
```
