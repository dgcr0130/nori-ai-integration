package com.nori.ai.integration.web;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;

/** 비동기 신원 조회가 종료 후 재사용된 Servlet 요청을 읽지 않도록 읽기 전용 입력을 분리합니다. */
final class AiRequestSnapshot {
    private AiRequestSnapshot() {}
    record Captured(HttpServletRequest request,Runnable end) {}
    static Captured capture(HttpServletRequest request) {
        Object lifetime=new Object();var valid=new java.util.concurrent.atomic.AtomicBoolean(true);
        var headers=new java.util.TreeMap<String,List<String>>(String.CASE_INSENSITIVE_ORDER);
        for(String name:Collections.list(request.getHeaderNames()))headers.put(name,List.copyOf(Collections.list(request.getHeaders(name))));
        var parameters=new LinkedHashMap<String,String[]>();request.getParameterMap().forEach((key,value)->parameters.put(key,value.clone()));
        Cookie[] source=request.getCookies();Cookie[] cookies=source==null?null:java.util.Arrays.stream(source).map(cookie->(Cookie)cookie.clone()).toArray(Cookie[]::new);
        var values=new LinkedHashMap<String,Object>();
        for(String method:List.of("getMethod","getRequestURI","getContextPath","getServletPath","getPathInfo","getPathTranslated","getQueryString","getScheme","getServerName","getServerPort","getRemoteAddr","getRemoteHost","getRemotePort","getLocalAddr","getLocalName","getLocalPort","getProtocol","isSecure","getRequestedSessionId","isRequestedSessionIdFromCookie","isRequestedSessionIdFromURL","getLocale","getCharacterEncoding","getContentType","getContentLength","getContentLengthLong","getDispatcherType","getHttpServletMapping","getRequestId","getProtocolRequestId")) {
            try {values.put(method,HttpServletRequest.class.getMethod(method).invoke(request));}
            catch(ReflectiveOperationException failure){throw new IllegalStateException("AI 신원 요청 입력을 보존할 수 없습니다.",failure);}
        }
        String requestUrl=request.getRequestURL().toString();var locales=List.copyOf(Collections.list(request.getLocales()));
        var view=(HttpServletRequest)Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),new Class<?>[]{HttpServletRequest.class},(proxy,method,args)->{
            String name=method.getName();
            if(name.equals("toString"))return "AI 읽기 전용 신원 요청";
            if(name.equals("hashCode"))return System.identityHashCode(proxy);
            if(name.equals("equals"))return proxy==args[0];
            if(values.containsKey(name))return values.get(name);
            return switch(name){
                case "getHeader" -> headers.getOrDefault(args[0].toString(),List.of()).stream().findFirst().orElse(null);
                case "getHeaders" -> Collections.enumeration(headers.getOrDefault(args[0].toString(),List.of()));
                case "getHeaderNames" -> Collections.enumeration(headers.keySet());
                case "getCookies" -> cookies==null?null:java.util.Arrays.stream(cookies).map(cookie->(Cookie)cookie.clone()).toArray(Cookie[]::new);
                case "getParameter" -> parameters.containsKey(args[0])?parameters.get(args[0])[0]:null;
                case "getParameterValues" -> parameters.containsKey(args[0])?parameters.get(args[0]).clone():null;
                case "getParameterNames" -> Collections.enumeration(parameters.keySet());
                case "getParameterMap" -> {var copy=new LinkedHashMap<String,String[]>();parameters.forEach((key,value)->copy.put(key,value.clone()));yield Collections.unmodifiableMap(copy);}
                case "getRequestURL" -> new StringBuffer(requestUrl);
                case "getLocales" -> Collections.enumeration(locales);
                default -> {
                    // 임의 역할 등 인자 있는 원본 읽기는 Servlet 재사용과 짧은 수명 fence로 순서화합니다. DB 조회는 이 잠금 밖입니다.
                    synchronized(lifetime){
                        if(!valid.get())throw new IllegalStateException("종료된 AI 신원 요청입니다.");
                        try{yield method.invoke(request,args);}
                        catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
                    }
                }
            };
        });
        return new Captured(view,()->{valid.set(false);synchronized(lifetime){/* 진행 중 원본 접근이 끝난 뒤에만 컨테이너에 반환합니다. */}});
    }
}
