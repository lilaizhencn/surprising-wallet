package com.surprising.wallet.job.withdraw;

import com.surprising.wallet.service.UtxoBatchService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** UTXO 链（BTC/LTC/DOGE/BCH）提现与归集错峰批处理调度任务。 */
@Component
public class UtxoBatchJob {
    private final UtxoBatchService batchService;

    public UtxoBatchJob(UtxoBatchService batchService) {
        this.batchService = batchService;
    }

    @Scheduled(scheduler = "withdrawTaskScheduler", cron = "0/30 * * * * ?")
    public void executeBtc() {
        batchService.execute("BTC");
    }

    @Scheduled(scheduler = "withdrawTaskScheduler", cron = "10/30 * * * * ?")
    public void executeLtc() {
        batchService.execute("LTC");
    }

    @Scheduled(scheduler = "withdrawTaskScheduler", cron = "12/30 * * * * ?")
    public void executeDoge() {
        batchService.execute("DOGE");
    }

    @Scheduled(scheduler = "withdrawTaskScheduler", cron = "14/30 * * * * ?")
    public void executeBch() {
        batchService.execute("BCH");
    }
}
