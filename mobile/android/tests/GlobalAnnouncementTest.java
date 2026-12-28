package com.christorng.androidcodextools;
import java.time.Instant;
public final class GlobalAnnouncementTest {
 public static void main(String[] args){
  String post="2026-12-27T01:21:52.000Z";
  String promise="Plus reset got a bit stuck, but done now. Tomorrow there is another one to celebrate the holidays. Lands by 4pm PST. https://t.co/kNRVie2zPr";
  assert "2026-12-28T00:00:00Z".equals(GlobalAnnouncement.explicitPacificDeadline(promise,post));
  assert "2026-07-08T23:30:00Z".equals(GlobalAnnouncement.explicitPacificDeadline("Reset today. Lands by 4:30 pm PDT.","2026-07-09T01:00:00Z"));
  assert GlobalAnnouncement.explicitPacificDeadline("Maybe another reset tomorrow.",post).isEmpty();
  assert GlobalAnnouncement.explicitPacificDeadline("Reset tomorrow. Lands by 4pm.",post).isEmpty();
  assert GlobalAnnouncement.explicitPacificDeadline("Reset tomorrow. Lands by 14pm PST.",post).isEmpty();
  long t=Instant.parse("2026-12-28T00:00:00Z").toEpochMilli();
  assert GlobalAnnouncement.pollIntervalMs(t,t+6*60000)==600000;
  assert GlobalAnnouncement.pollIntervalMs(t,t+4*3600000)==3600000;
  System.out.println("Explicit official deadline and near-deadline polling passed");
 }
}
