package cn.pixeltail.whitelist;

/** Ownership stored in the same disk record as an exact Minecraft whitelist entry. */
public interface OwnedEntry {
    String FIELD = "pixeltail_owner";

    String pixeltail$owner();

    void pixeltail$setOwner(String value);
}
