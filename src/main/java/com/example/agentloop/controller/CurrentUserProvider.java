package com.example.agentloop.controller;

/** 登录系统接入后，由实现从当前请求已认证的身份中取出用户 ID。 */
@FunctionalInterface
public interface CurrentUserProvider {
    String userId();
}
