package com.christorng.androidcodextools;

/** Pure scheduling rules so late delivery and duplicate handoffs can be tested
 * without a phone, account, or network.
 */
final class ScheduleDelivery {
    static final long GRACE_MS=15*60_000L;
    static final long FIVE_HOURS_MS=5*60*60_000L;
    static boolean isDue(long expected,long current,long now){
        return expected>0&&Math.abs(current-expected)<=2_000L&&now+2_000L>=expected;
    }
    static int nextContinuationIndex(long anchor,int count,long now,long followingAnchor){
        for(int slot=1;slot<=count;slot++){
            long next=anchor+slot*FIVE_HOURS_MS;
            if(next<now-GRACE_MS)continue;
            if(followingAnchor>0&&next+FIVE_HOURS_MS>followingAnchor+60_000L)break;
            return slot;
        }
        return -1;
    }
}
