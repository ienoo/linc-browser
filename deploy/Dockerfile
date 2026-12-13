# 灵雀浏览器 · 在线更新服务
#
# 只做一件事：把 version.json 和新版 apk 原样吐出去。
# 不引 nginx 官方镜像 —— 机房到 Docker Hub 和几个国内代理都不稳，
# 直接在集群内已有的 alpine 上装 nginx，构建快且不依赖外网拉大镜像。
#
# 构建（在发布机上）：
#   sudo docker build -t linc-update:1.0 /data/linc-update/build
# 重建时换 tag 即可，旧镜像留着当回滚点。

FROM docker.1ms.run/library/alpine:3.19

# 官方源拉取偏慢，换国内镜像；只装 nginx，其余都不要。
# 换部署环境时把这行镜像源改掉即可。
RUN sed -i 's#dl-cdn.alpinelinux.org#mirrors.aliyun.com#' /etc/apk/repositories \
 && apk add --no-cache nginx \
 && rm -f /etc/nginx/http.d/default.conf \
 && mkdir -p /www/apk

COPY nginx.conf /etc/nginx/http.d/linc.conf

EXPOSE 80

# daemon off 是容器里跑 nginx 的唯一正确姿势，否则主进程退出容器就停
CMD ["nginx", "-g", "daemon off;"]
