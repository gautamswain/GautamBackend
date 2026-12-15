package com.example

object MasterDataRepository {
    fun getOfficialBranches(): List<String> {
        val branches = mutableListOf<String>()
        val conn = TursoDatabaseService.getConnection() ?: return emptyList()
        try {
            val hasBranchTable = conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND LOWER(name)='branch';").use { rs ->
                    rs.next()
                }
            }
            val sql = if (hasBranchTable) {
                "SELECT DISTINCT TRIM(branchname) AS b FROM Branch WHERE TRIM(branchname) != '';"
            } else {
                "SELECT DISTINCT TRIM(branch_name_9) AS b FROM MasterData WHERE TRIM(branch_name_9) != '';"
            }
            conn.createStatement().use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        val b = rs.getString("b")?.trim() ?: ""
                        if (b.isNotBlank()) branches.add(b)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
        return branches
    }

    fun getOfficialDesignations(): List<DesignationEntity> {
        return DesignationRepository.getOfficialDesignations()
    }
}