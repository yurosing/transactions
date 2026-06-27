package com.tyurvib.transactions.model;

public class FilterData {
    public volatile FilterType filterType = FilterType.ALL;
    public volatile TimePeriod timePeriod = TimePeriod.ALL_TIME;
}