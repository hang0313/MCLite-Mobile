package com.mclite.launcher;

/** 接口业务错误：Router 统一回 {"ok":false,"error":...} 400。 */
public class ApiException extends Exception {
    public ApiException(String message) {
        super(message);
    }
}
