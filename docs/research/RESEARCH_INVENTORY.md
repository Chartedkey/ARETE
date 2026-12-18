# ARETE Research 0.4.11 · от поля к экрану

Срез исходного кода от 18.12.2026 · [Журнал проекта](../ARETE_MASTER_CONTEXT.md) · [Научная база](SCIENCE.md)

Для каждого показателя проверять цепочку «источник → переданный объект → разбор → текущая версия → допустимое сравнение → вывод». Настоящий каталог описывает код. Строки личных архивов и результаты сопоставления остаются локальными. Названия датчиков, ключи полей, число наблюдений и число физиологических характеристик отвечают на разные вопросы.

| Канал | Что предусмотрено | Граница |
| --- | --- | --- |
| Apple Health через Health Auto Export | 72 имени метрик, включая 33 поля питания и отдельную воду. Дополнительно тренировки, ЭКГ и события пульса | 21 привязка к строкам сравнения. Два имени массы, один источник стадий для нескольких строк. Факт приёма одного пакета не подтверждает полноту интервала |
| Google Health | 23 ресурса, включая exercise. 60 ключей наблюдений в каталоге ниже | 18 привязок к сравнению. Подтверждать платформу для каждой записи. Суточная сводка без платформы не подтверждает Fitbit |
| Garmin | 30 определений обычных метрик. Детали активности и FIT отдельно | 16 привязок к сравнению. Наличие определения не гарантирует работающую выдачу |
| COROS MCP | Чтение сна, среднего пульса, ночной ВСР и сводок тренировок | Экспериментальная ветка. Ошибка разбора не равна отсутствию измерения. До проверки не использовать в базе нормы |
| Watch Pilot 0.2.0 | Отдельный пакет. Сводка качества HR и IBI, отдельная ходьба с GPS, шагами и опциональным BLE | Поддержка сенсора в SDK, получение потока и доставка на телефон — три разных проверки. По TXT нельзя восстановить интервалы, ночную ВСР и стадии сна |
| Дневник, планы, ручное давление, Strava | Кандидаты для основного ARETE | В эту матрицу импорта не входят |

## Матрица сравнения

[Comparison](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/app/src/main/kotlin/io/github/chartedkey/arete/research/Comparison.kt) и [AppleComparison](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/app/src/main/kotlin/io/github/chartedkey/arete/research/AppleComparison.kt) задают 31 строку. Код источника в таблице не гарантирует, что появится значение. Необходимы допустимые единицы, метод и качество. Для Google ниже опущен префикс `google-health.`, для Garmin — `garmin.`.

| Код | Показатель | Ед. | Apple Health | Google Health | Garmin |
| --- | --- | --- | --- | --- | --- |
| SLEEP | Сон | s | sleep_analysis | sleep.summary.minutesAsleep | sleep |
| DEEP | Глубокий | s | sleep_analysis | sleep.stage.DEEP | deep_sleep |
| LIGHT | Лёгкий | s | sleep_analysis | sleep.stage.LIGHT | light_sleep |
| REM | REM | s | sleep_analysis | sleep.stage.REM | rem_sleep |
| AWAKE | Бодрствование | s | sleep_analysis | sleep.summary.minutesAwake | awake |
| REST | Пульс покоя | bpm | resting_heart_rate | daily-resting-heart-rate.beatsPerMinute | resting_hr |
| NON_REM | Пульс NREM | bpm | — | daily-heart-rate-variability.nonRemHeartRateBeatsPerMinute | — |
| GARMIN_HRV | HRV Garmin | ms | — | — | night_hrv |
| RMSSD | RMSSD | ms | — | daily-heart-rate-variability.averageHeartRateVariabilityMilliseconds | — |
| DEEP_RMSSD | RMSSD · глубокий сон | ms | — | daily-heart-rate-variability.deepSleepRootMeanSquareOfSuccessiveDifferencesMilliseconds | — |
| BREATHING | Дыхание во сне | breaths/min | — | respiratory-rate-sleep-summary.fullSleepStats.breathsPerMinute | sleep_respiration |
| RESP_DAY | Дыхание · сутки | breaths/min | respiratory_rate | daily-respiratory-rate.breathsPerMinute | respiration |
| OXYGEN | Средняя SpO₂ | % | blood_oxygen_saturation | daily-oxygen-saturation.averagePercentage | spo2_average |
| MIN_OXYGEN | Минимум SpO₂ | % | blood_oxygen_saturation | — | spo2_min |
| STEPS | Шаги | count | step_count | steps.count | steps |
| ACTIVE | Активная энергия | kcal | active_energy | active-energy-burned.kcal | active_calories |
| ENERGY | Общая энергия | kcal | — | total-calories.totalCalories.kcalSum | total_calories |
| VO2 | VO₂max | ml/kg/min | vo2_max | daily-vo2-max.vo2Max | — |
| STRESS | Стресс Garmin | score | — | — | stress |
| BATTERY | Body Battery · макс. | score | — | — | battery_max |
| TEMPERATURE | Кожа · ночь | °C | — | daily-sleep-temperature-derivations.nightlyTemperatureCelsius | — |
| BASELINE | Кожа · базовая | °C | — | daily-sleep-temperature-derivations.baselineTemperatureCelsius | — |
| WRIST | Запястье · ночь | °C | apple_sleeping_wrist_temperature | — | — |
| SDNN | HRV · SDNN | ms | heart_rate_variability | — | — |
| DRINKS | Напитки · Waterllama | mL | dietary_water | — | — |
| FOOD_WATER | Вода в продуктах | mL | dietary_water | — | — |
| UNKNOWN_WATER | Вода · прочее | mL | dietary_water | — | — |
| FOOD_ENERGY | Энергия пищи | kcal | dietary_energy | — | — |
| PROTEIN | Белки | g | protein | — | — |
| FAT | Жиры | g | total_fat | — | — |
| CARBS | Углеводы | g | carbohydrates | — | — |

### Что ограничивает сравнение

- Сон Apple группируется по источнику, разрыв свыше 30 минут разделяет эпизоды. Дата определяется по окончанию, бодрствование исключается из суммы. Это правило приложения. Для Google проверяют границы и пересечения стадий. При нескольких эпизодах сначала сопоставляют сами эпизоды.
- В отдельном сравнении пульса берутся полные пятиминутки общего интервала. Достаточно одной точки для среднего в ячейке. При редкой дискретизации явно показывать число точек, окно и число пропусков. Совпадение средних не гарантирует посекундной точности.
- При Google Health различать FITBIT, HEALTH_KIT, HEALTH_CONNECT и сводку без указания платформы. Для RMSSD проверяется метод. Источник приложения и физический датчик могут различаться.
- По Apple часть строк — среднее готовых значений, включая SDNN. Среднее коротких SDNN не равно SDNN за ночь. Минимум SpO₂ зависит от числа точек. Несколько источников или единиц в одной группе могут блокировать результат. Вода классифицируется эвристически по источнику Waterllama и описанию еды, остальное попадает в «прочее».
- Для общей статистики брать пересечение завершённых подходящих дней. Сохранять локальную дату, UTC и смещение. Запоздалые версии не должны менять объяснение, доступное человеку в момент выбора нагрузки.

## Тренировки и специальные данные

| Канал | Поля и потери при разборе | Практический вывод |
| --- | --- | --- |
| Apple · [AppleExport](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/app/src/main/kotlin/io/github/chartedkey/arete/research/AppleExport.kt) | Время, источник, идентификатор при наличии, название и длительность. В текст сводки идут distance, avgHeartRate, maxHeartRate, activeEnergyBurned, stepCadence при подходящей структуре | Отдельные heartRateData, heartRateRecovery, splits, segments, stepCount, погода, маршрут и metadata из объекта тренировки не используются для детального анализа. Нельзя восстановить интервалы нагрузки из одной сводки |
| Apple · метрики и [AppleCardiac](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/app/src/main/kotlin/io/github/chartedkey/arete/research/AppleCardiac.kt) | В обычном измерении используются qty либо Avg, поля времени, источник, детали. Вложенный heartbeatSeries не входит в AppleRow. ЭКГ и уведомления обрабатываются отдельно | Оставить исходные SDNN. Для эксперимента с интервалами потребуется отдельное чтение с учётом разрывов. Уведомления нельзя превращать в диагноз. Общий ZIP Research не заменяет выгрузку Apple |
| Google · [HealthNormalization](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/connectors/src/main/kotlin/io/github/chartedkey/arete/research/connectors/googlehealth/HealthNormalization.kt) | exercise обрабатывается отдельно от measurements. Тип, время, длительности, ЧСС, дистанция, скорость, темп, энергия, шаги, активные минуты зон, VO₂max бега, время по зонам и события при наличии | Для поздно появившейся автоактивности сравнить границы, не удваивать ручное занятие. Отсутствие training.csv или строки в нём не доказывает отсутствия занятия |
| Garmin · [GarminTraining](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/connectors/src/main/kotlin/io/github/chartedkey/arete/research/connectors/garmin/GarminTraining.kt) и [разбор FIT](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/docs/research/GARMIN_ACTIVITIES.md) | Развести API, FIT, сводку, круг, точку, таймер и подход. Различать время от старта, движения и таймера, скорость и темп, каденс и его дробную часть. Отдельно высота, мощность, механика, оценка воды и нагрузки, повторы, подходы, RPE и самочувствие | Не складывать точки дистанции и сводки. Проверить шкалу кода усилия, массу отягощения и принадлежность подхода упражнению. Незнакомые единицы блокируют тоннаж. Не выводить местное время точек без подтверждённого смещения |

## Словарь полей

Код паспорта задаёт область проверки в [научной базе](SCIENCE.md). Это указатель на метод и ограничения. Он не означает научного одобрения конкретной реализации. Прочерк в сравнении означает отсутствие прямой привязки в DailyMeasure. Для пульса отдельно отмечены окна.

### Apple Health

[AppleExport](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/app/src/main/kotlin/io/github/chartedkey/arete/research/AppleExport.kt). JSON задаёт единицу. Переводы поддерживаются выборочно, например кДж в ккал делением на 4,184. Воде, макронутриентам и витаминам требуется разная оценка полноты.

| Поле | Смысл | Ед. | Сравнение | Паспорт |
| --- | --- | --- | --- | --- |
| active_energy | Активная энергия | из JSON | ACTIVE | T1 |
| apple_exercise_time | Время упражнений | из JSON | — | T1 |
| apple_sleeping_wrist_temperature | Температура запястья во сне | из JSON | WRIST | S2 |
| apple_stand_hour | Часы стоя | из JSON | — | T1 |
| apple_stand_time | Время стоя | из JSON | — | T1 |
| basal_energy_burned | Основной обмен · энергия | из JSON | — | T1 |
| blood_oxygen_saturation | Насыщение кислородом | из JSON | OXYGEN, MIN_OXYGEN | S2 |
| body_fat_percentage | Доля жира | из JSON | — | N2 |
| body_mass | Масса тела | из JSON | — | N2 |
| body_mass_index | Индекс массы тела | из JSON | — | N2 |
| breathing_disturbances | Нарушения дыхания | из JSON | — | S2 |
| caffeine | Кофеин | из JSON | — | N3 |
| calcium | Кальций | из JSON | — | N3 |
| carbohydrates | Углеводы | из JSON | CARBS | N3 |
| cardio_recovery | Восстановление ЧСС | из JSON | — | R2 |
| cholesterol | Холестерин | из JSON | — | N3 |
| copper | Медь | из JSON | — | N3 |
| dietary_energy | Энергия пищи | из JSON | FOOD_ENERGY | N3 |
| dietary_sugar | Сахара | из JSON | — | N3 |
| dietary_water | Вода | из JSON | DRINKS, FOOD_WATER, UNKNOWN_WATER | N1 |
| environmental_audio_exposure | Звуковая экспозиция | из JSON | — | S3 |
| fiber | Клетчатка | из JSON | — | N3 |
| flights_climbed | Подъёмы по лестнице | из JSON | — | T1 |
| folate | Фолаты | из JSON | — | N3 |
| heart_rate | Пульс | из JSON | Окна ЧСС | R2 |
| heart_rate_variability | ВСР · поле Apple | из JSON | SDNN | H2 |
| height | Рост | из JSON | — | N2 |
| iron | Железо | из JSON | — | N3 |
| lean_body_mass | Безжировая масса | из JSON | — | N2 |
| magnesium | Магний | из JSON | — | N3 |
| manganese | Марганец | из JSON | — | N3 |
| monounsaturated_fat | Мононенасыщенные жиры | из JSON | — | N3 |
| niacin | Ниацин | из JSON | — | N3 |
| pantothenic_acid | Пантотеновая кислота | из JSON | — | N3 |
| phosphorus | Фосфор | из JSON | — | N3 |
| physical_effort | Физическое усилие | из JSON | — | T1 |
| polyunsaturated_fat | Полиненасыщенные жиры | из JSON | — | N3 |
| potassium | Калий | из JSON | — | N3 |
| protein | Белок | из JSON | PROTEIN | N3 |
| respiratory_rate | Частота дыхания | из JSON | RESP_DAY | S2 |
| resting_heart_rate | Пульс покоя | из JSON | REST | R1 |
| riboflavin | Рибофлавин | из JSON | — | N3 |
| running_ground_contact_time | Контакт с землёй | из JSON | — | T2 |
| running_power | Мощность бега | из JSON | — | T2 |
| running_speed | Скорость бега | из JSON | — | T2 |
| running_stride_length | Длина шага при беге | из JSON | — | T2 |
| running_vertical_oscillation | Вертикальные колебания | из JSON | — | T2 |
| saturated_fat | Насыщенные жиры | из JSON | — | N3 |
| selenium | Селен | из JSON | — | N3 |
| sleep_analysis | Эпизоды и стадии сна | из JSON | SLEEP, DEEP, LIGHT, REM, AWAKE | S1 |
| sodium | Натрий | из JSON | — | N3 |
| stair_speed_down | Скорость спуска | из JSON | — | T2 |
| stair_speed_up | Скорость подъёма | из JSON | — | T2 |
| step_count | Шаги | из JSON | STEPS | T1 |
| thiamin | Тиамин | из JSON | — | N3 |
| total_fat | Жиры | из JSON | FAT | N3 |
| vitamin_a | Витамин A | из JSON | — | N3 |
| vitamin_b12 | Витамин B12 | из JSON | — | N3 |
| vitamin_b6 | Витамин B6 | из JSON | — | N3 |
| vitamin_c | Витамин C | из JSON | — | N3 |
| vitamin_d | Витамин D | из JSON | — | N3 |
| vitamin_e | Витамин E | из JSON | — | N3 |
| vitamin_k | Витамин K | из JSON | — | N3 |
| vo2_max | Оценка VO₂max | из JSON | VO2 | T2 |
| walking_asymmetry_percentage | Асимметрия ходьбы | из JSON | — | T2 |
| walking_double_support_percentage | Двойная опора | из JSON | — | T2 |
| walking_heart_rate_average | Средняя ЧСС при ходьбе | из JSON | — | R2 |
| walking_running_distance | Дистанция ходьбы и бега | из JSON | — | T1 |
| walking_speed | Скорость ходьбы | из JSON | — | T2 |
| walking_step_length | Длина шага при ходьбе | из JSON | — | T2 |
| weight_body_mass | Масса тела | из JSON | — | N2 |
| zinc | Цинк | из JSON | — | N3 |

### Google Health

[GoogleHealthApi](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/connectors/src/main/kotlin/io/github/chartedkey/arete/research/connectors/googlehealth/GoogleHealthApi.kt) и [HealthNormalization](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/connectors/src/main/kotlin/io/github/chartedkey/arete/research/connectors/googlehealth/HealthNormalization.kt). Префикс google-health. опущен. Учтены 60 ключей, включая программные категории UNKNOWN по смыслу, границы зон и длительности activity-level и sedentary-period. Прочие служебные ключи покрытия ресурсов исключены. minutesAsleep в API переводится в секунды, distance.millimeters в метры. source-unit означает неуточнённую единицу.

| Поле | Смысл | Ед. | Сравнение | Паспорт |
| --- | --- | --- | --- | --- |
| active-energy-burned.kcal | Активные калории · интервалы | kcal | ACTIVE | T1 |
| active-minutes.ACTIVITY_LEVEL_TYPE_UNSPECIFIED | Активные минуты · ACTIVITY_LEVEL_TYPE_UNSPECIFIED | min | — | T1 |
| active-minutes.LIGHTLY_ACTIVE | Активные минуты · LIGHTLY_ACTIVE | min | — | T1 |
| active-minutes.MODERATELY_ACTIVE | Активные минуты · MODERATELY_ACTIVE | min | — | T1 |
| active-minutes.SEDENTARY | Активные минуты · SEDENTARY | min | — | T1 |
| active-minutes.VERY_ACTIVE | Активные минуты · VERY_ACTIVE | min | — | T1 |
| active-zone-minutes.activeZoneMinutes | Минуты активных зон | min | — | T1 |
| activity-level | Длительность уровня активности | s | — | T1 |
| daily-heart-rate-variability.averageHeartRateVariabilityMilliseconds | Суточная ВСР · RMSSD | ms | RMSSD | H2 |
| daily-heart-rate-variability.deepSleepRootMeanSquareOfSuccessiveDifferencesMilliseconds | ВСР глубокого сна · RMSSD | ms | DEEP_RMSSD | H2 |
| daily-heart-rate-variability.entropy | Энтропия ВСР · Google | source-unit | — | H2 |
| daily-heart-rate-variability.nonRemHeartRateBeatsPerMinute | Пульс в NREM | bpm | NON_REM | R2 |
| daily-heart-rate-zones.HEART_RATE_ZONE_TYPE_UNSPECIFIED.max | Граница зоны · HEART_RATE_ZONE_TYPE_UNSPECIFIED max | bpm | — | R2 |
| daily-heart-rate-zones.HEART_RATE_ZONE_TYPE_UNSPECIFIED.min | Граница зоны · HEART_RATE_ZONE_TYPE_UNSPECIFIED min | bpm | — | R2 |
| daily-heart-rate-zones.LIGHT.max | Граница зоны · LIGHT max | bpm | — | R2 |
| daily-heart-rate-zones.LIGHT.min | Граница зоны · LIGHT min | bpm | — | R2 |
| daily-heart-rate-zones.MODERATE.max | Граница зоны · MODERATE max | bpm | — | R2 |
| daily-heart-rate-zones.MODERATE.min | Граница зоны · MODERATE min | bpm | — | R2 |
| daily-heart-rate-zones.PEAK.max | Граница зоны · PEAK max | bpm | — | R2 |
| daily-heart-rate-zones.PEAK.min | Граница зоны · PEAK min | bpm | — | R2 |
| daily-heart-rate-zones.VIGOROUS.max | Граница зоны · VIGOROUS max | bpm | — | R2 |
| daily-heart-rate-zones.VIGOROUS.min | Граница зоны · VIGOROUS min | bpm | — | R2 |
| daily-oxygen-saturation.averagePercentage | Средняя SpO₂ | % | OXYGEN | S2 |
| daily-oxygen-saturation.lowerBoundPercentage | Нижняя статистическая граница SpO₂ | % | — | S2 |
| daily-oxygen-saturation.standardDeviationPercentage | Стандартное отклонение SpO₂ | % | — | S2 |
| daily-oxygen-saturation.upperBoundPercentage | Верхняя статистическая граница SpO₂ | % | — | S2 |
| daily-respiratory-rate.breathsPerMinute | Частота дыхания | breaths/min | RESP_DAY | S2 |
| daily-resting-heart-rate.beatsPerMinute | Пульс в покое | bpm | REST | R1 |
| daily-sleep-temperature-derivations.baselineTemperatureCelsius | Базовая температура кожи · оценка | °C | BASELINE | S2 |
| daily-sleep-temperature-derivations.nightlyTemperatureCelsius | Ночная температура кожи · оценка | °C | TEMPERATURE | S2 |
| daily-sleep-temperature-derivations.relativeNightlyStddev30dCelsius | Отклонение ночной температуры · 30 дней | °C | — | S2 |
| daily-vo2-max.vo2Max | Суточная VO₂ max · Fitbit | ml/kg/min | VO2 | T2 |
| distance.millimeters | Дистанция · интервалы | m | — | T1 |
| heart-rate-variability.metadata.highFrequencyPower | ВСР · мощность HF | source-unit | — | H2 |
| heart-rate-variability.metadata.lowFrequencyPower | ВСР · мощность LF | source-unit | — | H2 |
| heart-rate-variability.rootMeanSquareOfSuccessiveDifferencesMilliseconds | ВСР · RMSSD | ms | — | H2 |
| heart-rate.beatsPerMinute | Пульс | bpm | Окна ЧСС | R2 |
| oxygen-saturation.percentage | SpO₂ | % | — | S2 |
| respiratory-rate-sleep-summary.deepSleepStats.breathsPerMinute | Дыхание · глубокий | breaths/min | — | S2 |
| respiratory-rate-sleep-summary.fullSleepStats.breathsPerMinute | Дыхание · весь сон | breaths/min | BREATHING | S2 |
| respiratory-rate-sleep-summary.lightSleepStats.breathsPerMinute | Дыхание · лёгкий | breaths/min | — | S2 |
| respiratory-rate-sleep-summary.remSleepStats.breathsPerMinute | Дыхание · REM | breaths/min | — | S2 |
| run-vo2-max.runVo2Max | Беговая VO₂ max | ml/kg/min | — | T2 |
| sedentary-period | Малоподвижный период | s | — | T1 |
| sleep.stage.ASLEEP | Сон (классический) | s | — | S1 |
| sleep.stage.AWAKE | Бодрствование | s | — | S1 |
| sleep.stage.DEEP | Глубокий сон | s | DEEP | S1 |
| sleep.stage.LIGHT | Лёгкий сон | s | LIGHT | S1 |
| sleep.stage.OUT_OF_BED | Вне постели | s | — | S1 |
| sleep.stage.REM | REM | s | REM | S1 |
| sleep.stage.RESTLESS | Беспокойный сон | s | — | S1 |
| sleep.stage.SHORT_AWAKENING | Короткое пробуждение | s | — | S1 |
| sleep.summary.minutesAfterWakeUp | После пробуждения | s | — | S1 |
| sleep.summary.minutesAsleep | Сон | s | SLEEP | S1 |
| sleep.summary.minutesAwake | Бодрствование во сне | s | AWAKE | S1 |
| sleep.summary.minutesInSleepPeriod | Период сна | s | — | S1 |
| sleep.summary.minutesToFallAsleep | Время засыпания | s | — | S1 |
| steps.count | Шаги · интервалы | count | STEPS | T1 |
| total-calories.totalCalories.kcalSum | Общие калории · Google Wearables | kcal | ENERGY | T1 |
| vo2-max.vo2Max | VO₂ max | ml/kg/min | — | T2 |

### Garmin

[GarminNormalization](https://github.com/Chartedkey/ARETE/blob/1740e6cd0fdd3178292f5f241a3e4f62cd8794d7/android/research/connectors/src/main/kotlin/io/github/chartedkey/arete/research/connectors/garmin/GarminNormalization.kt). Префикс garmin. опущен. Фирменные баллы сравнивать только внутри одной методики.

| Поле | Смысл | Ед. | Сравнение | Паспорт |
| --- | --- | --- | --- | --- |
| active_calories | Активные калории | kcal | ACTIVE | T1 |
| awake | Бодрствование в окне сна | s | AWAKE | S1 |
| baseline_high | Верхняя граница диапазона ВСР | ms | — | H2 |
| baseline_low | Нижняя граница диапазона ВСР | ms | — | H2 |
| baseline_low_upper | Верхняя граница низкой ВСР | ms | — | H2 |
| battery_latest | Последний уровень Body Battery | score | — | W1 |
| battery_max | Максимум Body Battery | score | BATTERY | W1 |
| battery_min | Минимум Body Battery | score | — | W1 |
| battery_series | Ряд Body Battery | score | — | W1 |
| deep_sleep | Глубокий сон | s | DEEP | S1 |
| heart_rate | Суточный ряд пульса | bpm | Окна ЧСС | R2 |
| high_stress | Продолжительность высокого стресса | s | — | W1 |
| hrv_series | Ночной ряд ВСР Garmin | ms | — | H2 |
| light_sleep | Лёгкий сон | s | LIGHT | S1 |
| low_stress | Продолжительность низкого стресса | s | — | W1 |
| medium_stress | Продолжительность среднего стресса | s | — | W1 |
| naps | Дневной сон | s | — | S1 |
| night_hrv | Ночная ВСР Garmin | ms | GARMIN_HRV | H2 |
| rem_sleep | REM-сон | s | REM | S1 |
| respiration | Средняя частота дыхания | breaths/min | RESP_DAY | S2 |
| rest_duration | Продолжительность покоя | s | — | W1 |
| resting_hr | Пульс покоя | bpm | REST | R1 |
| sleep | Продолжительность сна | s | SLEEP | S1 |
| sleep_respiration | Дыхание во сне | breaths/min | BREATHING | S2 |
| spo2_average | Средняя SpO₂ | % | OXYGEN | S2 |
| spo2_min | Минимальная SpO₂ | % | MIN_OXYGEN | S2 |
| spo2_series | Ряд SpO₂ | % | — | S2 |
| steps | Шаги | count | STEPS | T1 |
| stress | Средний стресс Garmin | score | STRESS | W1 |
| total_calories | Общие калории | kcal | ENERGY | T1 |

## Проверка следующего экспорта

1. Сохранить каждый срез отдельно. Посчитать все строки, старые версии, пустые значения и текущие непустые по каналу, платформе, метрике, единице и методу. Включать нули, если это действительные измерения. Даты и счётчики сверять с манифестом и источником, если он предоставляет итог.
2. Для Apple считать отдельные файлы и пересечение. Совпадение названия поля не означает дубликат. Точные копии строк различать от исправлений и разных способов группировки. Сравнить принятые, спорные и пропущенные пакеты с устройством.
3. Зафиксировать окно наблюдения и знаменатель покрытия для каждого расчёта. Для времени в постели нужен независимый контекст. Сверить остановки, пропуски и переход через полночь. Отделить смену устройства, внешнего датчика или алгоритма от изменения физиологии.
4. Для каждой тренировки связать версии по времени, виду и подтверждённым идентификаторам. Хранить оригиналы отдельно. При сомнении исключить автоматическое сложение. Сначала проверить упражнение и единицы, затем сравнивать подходы.
5. Не публиковать реальные экспорты, сигналы, маршруты и результаты личных сравнений. Для регрессионных тестов использовать синтетические записи из научной базы.
