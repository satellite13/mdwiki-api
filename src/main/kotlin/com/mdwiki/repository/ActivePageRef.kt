package com.mdwiki.repository

/** Проекция активной страницы (slug + путь файла): full-sync job считает орфанов без загрузки тел страниц. */
interface ActivePageRef {
    fun getSlug(): String
    fun getFilePath(): String?
}
