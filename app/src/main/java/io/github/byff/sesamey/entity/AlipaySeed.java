package io.github.byff.sesamey.entity;

import java.util.ArrayList;
import java.util.List;

public class AlipaySeed extends IdAndName {
    private static List<AlipaySeed> list;

    public AlipaySeed(String id, String name) {
        this.id = id;
        this.name = name;
    }

    public static List<AlipaySeed> getList() {
        if (list == null) {
            list = new ArrayList<>();
            list.add(new AlipaySeed("apple", "苹果"));
            list.add(new AlipaySeed("pear", "梨子"));
            list.add(new AlipaySeed("lemon", "柠檬"));
            list.add(new AlipaySeed("mango", "芒果"));
            list.add(new AlipaySeed("garlic", "大蒜头"));
            list.add(new AlipaySeed("onion", "洋葱"));
            list.add(new AlipaySeed("orange", "柑橘"));
            list.add(new AlipaySeed("kiwi", "猕猴桃"));
            list.add(new AlipaySeed("mandarin", "橙"));
        }
        return list;
    }
}
