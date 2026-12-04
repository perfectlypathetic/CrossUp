package com.example.crossup

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Uygulama ömrü boyunca yaşayan arka plan kapsamı.
 *
 * Ekran kapansa bile yarıda kalmaması gereken "ateşle-unut" işler (bulut eşitleme, veritabanı sıfırlama,
 * dışa aktarma) için kullanılır. Ham `Thread {}` yerine: hatalar loglanır, iş parçacıkları havuzdan gelir.
 * Ekrana bağlı işler için Activity'nin kendi kapsamı kullanılmalıdır.
 */
object AppScope : CoroutineScope by CoroutineScope(
    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
        GameLog.e("AppScope", "arka plan işi hata verdi", e)
    }
)
