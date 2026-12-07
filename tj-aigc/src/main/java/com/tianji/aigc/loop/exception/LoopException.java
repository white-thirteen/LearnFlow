package com.tianji.aigc.loop.exception;

import com.tianji.common.exceptions.CommonException;

public class LoopException extends CommonException {
    public LoopException(int status, String message) { super(status, message); }
    @Override public int getStatus() { return getCode(); }
}
