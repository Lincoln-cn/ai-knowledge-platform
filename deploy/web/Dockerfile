# 交付形态的前端容器（`#384`）：nginx 托管构建产物 + 反代 /api 到 app
#
# ★ 构建上下文是**仓库根**（不是 deploy/web/）：产物与配置分别在 frontend/dist 和 deploy/web 下。
#   前置：cd frontend && npm run build   （产物 frontend/dist，不进版本库）
#
#   docker build -f deploy/web/Dockerfile -t ai-knowledge-platform-web:dev .
FROM nginx:1.27-alpine

# ★ 用 conf.d/default.conf：基础镜像自带的 default.conf 会监听 80 且 root 指向
#   /usr/share/nginx/html，覆盖它比新增 server 块更不容易出现"两个 server 抢 80"。
COPY deploy/web/nginx.conf /etc/nginx/conf.d/default.conf

# 前端构建产物（hash 路由，index.html + assets/）
COPY frontend/dist/ /usr/share/nginx/html/

EXPOSE 80
