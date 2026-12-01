package com.myshop.backup;

import com.myshop.constant.ErrorCode;
import com.myshop.exception.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.util.concurrent.Semaphore;

@Component
public class BackupOperations {
    private final Semaphore slot = new Semaphore(1);
    void acquire() {
        if (!slot.tryAcquire()) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS,
                "已有备份或还原任务正在进行", HttpStatus.TOO_MANY_REQUESTS);
    }
    void release() { slot.release(); }
}
